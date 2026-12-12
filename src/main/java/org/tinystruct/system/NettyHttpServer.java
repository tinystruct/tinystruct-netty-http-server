/*******************************************************************************
 * Copyright  (c) 2013, 2025 James M. ZHOU
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *******************************************************************************/
package org.tinystruct.system;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.*;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.pkitesting.CertificateBuilder;
import io.netty.pkitesting.X509Bundle;
import org.tinystruct.AbstractApplication;
import org.tinystruct.ApplicationException;
import org.tinystruct.handler.HttpRequestHandler;
import org.tinystruct.handler.HttpResponseCompressor;
import org.tinystruct.handler.HttpStaticFileHandler;
import org.tinystruct.application.Container;
import org.tinystruct.http.Reforward;
import org.tinystruct.http.Request;
import org.tinystruct.http.Response;
import org.tinystruct.http.SSEPushManager;
import org.tinystruct.http.Session;
import org.tinystruct.http.SessionEvent;
import org.tinystruct.http.SessionListener;
import org.tinystruct.http.SessionManager;
import org.tinystruct.system.annotation.Action;
import org.tinystruct.system.annotation.Argument;

import org.tinystruct.system.util.ServerExecutorFactory;

import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * NettyHttpServer is a Netty-based HTTP server implementation for the tinystruct framework.
 *
 * <p>Configuration options:</p>
 * <ul>
 *   <li>server-port: The port to listen on (default: 8080)</li>
 *   <li>logging.enabled: Enable Netty channel logging (default: false)</li>
 *   <li>logging.level: Netty logging level (TRACE, DEBUG, INFO, WARN, ERROR) (default: INFO)</li>
 *   <li>server.compression.enabled: gzip/deflate action responses when the client sends Accept-Encoding (default: false)</li>
 *   <li>server.compression.level: zlib level, 1 (fastest) to 9 (smallest) (default: 6)</li>
 *   <li>server.compression.min_length: smallest response body in bytes that is compressed (default: 1024)</li>
 *   <li>server.compression.brotli.enabled: also offer br when brotli4j is on the classpath (default: true)</li>
 *   <li>server.compression.brotli.quality: Brotli quality, 0 (fastest) to 11 (smallest) (default: 4)</li>
 *   <li>server.compression.brotli.window: Brotli window, log2 of its size, 10 to 24 (default: 22)</li>
 * </ul>
 *
 * <p>Example usage:</p>
 * <pre>
 * bin/dispatcher start --import org.tinystruct.system.NettyHttpServer --server-port 8080 --logging.enabled true --logging.level INFO
 * </pre>
 */
public class NettyHttpServer extends AbstractApplication implements Bootstrap {
    private static final boolean SSL = System.getProperty("ssl") != null;
    private static final int MAX_CONTENT_LENGTH = 64 * 1024 * 1024; // 64 MB
    private static final int SO_BACKLOG = 8192;
    private static final String[] TLS_PROTOCOLS = {"TLSv1.3", "TLSv1.2"};
    private static final List<String> TLS_CIPHERS = Arrays.asList(
            "TLS_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"
    );
    private static final long SSL_SESSION_CACHE_SIZE = 1_048_576L;
    static final String COMPRESSION_ENABLED_KEY = "server.compression.enabled";
    static final String COMPRESSION_LEVEL_KEY = "server.compression.level";
    static final String COMPRESSION_MIN_LENGTH_KEY = "server.compression.min_length";
    static final String COMPRESSION_BROTLI_ENABLED_KEY = "server.compression.brotli.enabled";
    static final String COMPRESSION_BROTLI_QUALITY_KEY = "server.compression.brotli.quality";
    static final String COMPRESSION_BROTLI_WINDOW_KEY = "server.compression.brotli.window";
    private final int cores = Runtime.getRuntime().availableProcessors();
    private final boolean useEpoll = Epoll.isAvailable();
    private final EventLoopGroup bossgroup;
    private final EventLoopGroup workgroup;
    private final Logger logger = Logger.getLogger(NettyHttpServer.class.getName());
    private ExecutorService asyncExecutor;
    private int port = 8080;
    private int sslPort = -1;
    private int maxContentLength = MAX_CONTENT_LENGTH;
    private ChannelFuture future;
    private final List<Channel> serverChannels = new CopyOnWriteArrayList<>();
    private SessionListener sessionListener;

    public NettyHttpServer() {
        if (useEpoll) {
            // Single unified group: each worker thread accepts and processes its own connections
            this.workgroup = new MultiThreadIoEventLoopGroup(cores, EpollIoHandler.newFactory());
            this.bossgroup = this.workgroup;
        } else {
            // Fallback for non-Linux environments (no SO_REUSEPORT)
            this.bossgroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
            this.workgroup = new MultiThreadIoEventLoopGroup(cores, NioIoHandler.newFactory());
        }
    }

    @Override
    public void init() {
        if (this.getConfiguration().get("default.http.max_content_length") != null && !this.getConfiguration().get("default.http.max_content_length").isEmpty()) {
            this.maxContentLength = Integer.parseInt(this.getConfiguration().get("default.http.max_content_length"));
        }
        this.setTemplateRequired(false);
    }

    @Override
    public String version() {
        return null;
    }

    @Action(value = "start", description = "Start up the netty-based http server.", options = {
            @Argument(key = "server-port", description = "Server port"),
            @Argument(key = "ssl-port", description = "HTTPS server port for dual-port HTTP + HTTPS in one JVM"),
            @Argument(key = "ssl-cert", description = "Path to PEM certificate chain file"),
            @Argument(key = "ssl-key", description = "Path to PEM private key file"),
            @Argument(key = "max-content-length", description = "Max content length"),
            @Argument(key = "http.proxyHost", description = "Proxy host for http"),
            @Argument(key = "http.proxyPort", description = "Proxy port for http"),
            @Argument(key = "https.proxyHost", description = "Proxy host for https"),
            @Argument(key = "https.proxyPort", description = "Proxy port for https"),
            @Argument(key = "logging.enabled", description = "Enable Netty logging (default: false)"),
            @Argument(key = "logging.level", description = "Netty logging level (TRACE, DEBUG, INFO, WARN, ERROR) (default: INFO)"),
            @Argument(key = "server-virtual-threads", description = "Enable virtual threads for async actions (Java 21+, default: false)"),
            @Argument(key = "server-compression", description = "Compress responses (br when brotli4j is present, gzip, deflate) when the client accepts it (default: false)")
    }, example = "bin/dispatcher start --import org.tinystruct.system.NettyHttpServer --server-port 777", mode = Action.Mode.CLI)
    @Override
    public void start() throws ApplicationException {
        if (this.getConfiguration().get("server.port") != null && !this.getConfiguration().get("server.port").trim().isEmpty()) {
            port = Integer.parseInt(this.getConfiguration().get("server.port"));
        }
        if (this.getConfiguration().get("server.ssl.port") != null && !this.getConfiguration().get("server.ssl.port").trim().isEmpty()) {
            sslPort = Integer.parseInt(this.getConfiguration().get("server.ssl.port").trim());
        }

        if (getContext() != null) {
            if (getContext().getAttribute("--server-port") != null && !getContext().getAttribute("--server-port").toString().trim().isEmpty()) {
                this.port = Integer.parseInt(getContext().getAttribute("--server-port").toString());
            }

            if (getContext().getAttribute("--ssl-port") != null && !getContext().getAttribute("--ssl-port").toString().trim().isEmpty()) {
                this.sslPort = Integer.parseInt(getContext().getAttribute("--ssl-port").toString().trim());
            }

            if (getContext().getAttribute("--ssl-cert") != null && !getContext().getAttribute("--ssl-cert").toString().trim().isEmpty()) {
                getConfiguration().set("ssl.certificate.path", getContext().getAttribute("--ssl-cert").toString().trim());
            }

            if (getContext().getAttribute("--ssl-key") != null && !getContext().getAttribute("--ssl-key").toString().trim().isEmpty()) {
                getConfiguration().set("ssl.key.path", getContext().getAttribute("--ssl-key").toString().trim());
            }

            if (getContext().getAttribute("--max-content-length") != null && !getContext().getAttribute("--max-content-length").toString().trim().isEmpty()) {
                this.maxContentLength = Integer.parseInt(getContext().getAttribute("--max-content-length").toString());
            }

            if (getContext().getAttribute("--http.proxyHost") != null && getContext().getAttribute("--http.proxyPort") != null) {
                System.setProperty("http.proxyHost", getContext().getAttribute("--http.proxyHost").toString());
                System.setProperty("http.proxyPort", getContext().getAttribute("--http.proxyPort").toString());
            }

            if (getContext().getAttribute("--https.proxyHost") != null && getContext().getAttribute("--https.proxyPort") != null) {
                System.setProperty("https.proxyHost", getContext().getAttribute("--https.proxyHost").toString());
                System.setProperty("https.proxyPort", getContext().getAttribute("--https.proxyPort").toString());
            }

            // Handle logging configuration from command line arguments
            if (getContext().getAttribute("--logging.enabled") != null) {
                getConfiguration().set("logging.enabled", getContext().getAttribute("--logging.enabled").toString());
            }

            if (getContext().getAttribute("--logging.level") != null) {
                getConfiguration().set("logging.level", getContext().getAttribute("--logging.level").toString());
            }

            if (getContext().getAttribute("--server-virtual-threads") != null) {
                getConfiguration().set(ServerExecutorFactory.VIRTUAL_THREADS_KEY,
                        getContext().getAttribute("--server-virtual-threads").toString());
            }

            if (getContext().getAttribute("--server-compression") != null) {
                getConfiguration().set(COMPRESSION_ENABLED_KEY, getContext().getAttribute("--server-compression").toString());
            }
        }

        // Add shutdown hook BEFORE starting server
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            logger.info("Shutting down HTTP server...");
            stop();
        }));

        System.out.println(ApplicationManager.call("--logo", null, Action.Mode.CLI));

        String charsetName = null;
        Settings settings = new Settings();
        if (settings.get("default.file.encoding") != null) charsetName = settings.get("default.file.encoding");

        if (charsetName != null && !charsetName.trim().isEmpty()) System.setProperty("file.encoding", charsetName);

        settings.set("language", "zh_CN");
        if (settings.get("system.directory") == null) settings.set("system.directory", System.getProperty("user.dir"));

        try {
            // Initialize the application manager with the configuration.
            ApplicationManager.init(settings);
        } catch (ApplicationException e) {
            logger.log(Level.SEVERE, e.getMessage(), e);
        }

        // Synchronize settings overrides from configuration (e.g. CLI --server-virtual-threads or test Settings)
        if (getConfiguration() != null) {
            String vt = getConfiguration().get(ServerExecutorFactory.VIRTUAL_THREADS_KEY);
            if (vt != null && !vt.trim().isEmpty()) {
                settings.set(ServerExecutorFactory.VIRTUAL_THREADS_KEY, vt);
            }
            String maxThreads = getConfiguration().get("default.server.threads.max");
            if (maxThreads != null && !maxThreads.trim().isEmpty()) {
                settings.set("default.server.threads.max", maxThreads);
            }
            String certPath = getConfiguration().get("ssl.certificate.path");
            if (certPath != null && !certPath.trim().isEmpty()) {
                settings.set("ssl.certificate.path", certPath);
            }
            String keyPath = getConfiguration().get("ssl.key.path");
            if (keyPath != null && !keyPath.trim().isEmpty()) {
                settings.set("ssl.key.path", keyPath);
            }
            String staticEnabled = getConfiguration().get("server.static.enabled");
            if (staticEnabled != null && !staticEnabled.trim().isEmpty()) {
                settings.set("server.static.enabled", staticEnabled);
            }
            for (String key : new String[]{COMPRESSION_ENABLED_KEY, COMPRESSION_LEVEL_KEY, COMPRESSION_MIN_LENGTH_KEY,
                    COMPRESSION_BROTLI_ENABLED_KEY, COMPRESSION_BROTLI_QUALITY_KEY, COMPRESSION_BROTLI_WINDOW_KEY}) {
                String value = getConfiguration().get(key);
                if (value != null && !value.trim().isEmpty()) {
                    settings.set(key, value.trim());
                }
            }
        }
        this.asyncExecutor = ServerExecutorFactory.createServerExecutor(
                settings, 0, "tinystruct-netty-async-", false);
        // Add LoggingHandler only if logging is enabled in configuration
        final boolean loggingEnabled = Boolean.parseBoolean(settings.getOrDefault("logging.enabled", "false"));
        LogLevel parsedLogLevel = LogLevel.INFO;
        if (loggingEnabled) {
            String logLevelStr = settings.getOrDefault("logging.level", "INFO");
            try {
                parsedLogLevel = LogLevel.valueOf(logLevelStr);
            } catch (IllegalArgumentException e) {
                logger.warning("Invalid log level: " + logLevelStr + ", using INFO");
            }
        } else {
            logger.info("Netty channel logging is disabled. Set logging.enabled=true to enable.");
        }
        final LogLevel logLevel = parsedLogLevel;
        long start = System.currentTimeMillis();
        try {
            final boolean dualPortTls = this.sslPort > 0;
            final SslContext sslCtx = (dualPortTls || SSL) ? configureSsl(settings) : null;

            final int maxContentLength = this.maxContentLength;
            final Supplier<HttpResponseCompressor> compression = compressorFactory(settings);
            final boolean staticEnabled = Boolean.parseBoolean(settings.getOrDefault("server.static.enabled", "true"));
            final HttpStaticFileHandler sharedStaticHandler;
            if (staticEnabled) {
                String staticDirConfig = settings.get("server.static.dirs");
                if (staticDirConfig == null || staticDirConfig.trim().isEmpty()) {
                    staticDirConfig = settings.getOrDefault("server.static.dir", HttpStaticFileHandler.DEFAULT_STATIC_DIR);
                }
                List<Path> staticBaseDirs = HttpStaticFileHandler.resolveBaseDirs(staticDirConfig);
                sharedStaticHandler = new HttpStaticFileHandler(staticBaseDirs);
            } else {
                sharedStaticHandler = null;
            }

            // Drop the per-session application clones when a session ends.
            this.sessionListener = event -> {
                if (event.getType() == SessionEvent.Type.DESTROYED && event.getSession() != null) {
                    Container.getInstance().removeContext(event.getSession().getId());
                }
            };
            SessionManager.getInstance().addListener(this.sessionListener);

            // Bind primary port (plain HTTP in dual-port mode, or HTTPS in legacy -Dssl mode).
            final SslContext primarySslCtx = dualPortTls ? null : sslCtx;
            final HttpRequestHandler primaryHandler = new HttpRequestHandler(getConfiguration(), asyncExecutor, primarySslCtx != null);
            ServerBootstrap primaryBootstrap = createBootstrap(primarySslCtx, loggingEnabled, logLevel, maxContentLength, compression, sharedStaticHandler, primaryHandler);
            int primaryListeners = bindPort(primaryBootstrap, port);

            // In dual-port mode, bind HTTPS on sslPort sharing the exact same event loop group and allocator.
            int tlsListeners = 0;
            if (dualPortTls && sslCtx != null) {
                final HttpRequestHandler tlsHandler = new HttpRequestHandler(getConfiguration(), asyncExecutor, true);
                ServerBootstrap tlsBootstrap = createBootstrap(sslCtx, loggingEnabled, logLevel, maxContentLength, compression, sharedStaticHandler, tlsHandler);
                tlsListeners = bindPort(tlsBootstrap, sslPort);
            }

            if (dualPortTls) {
                logger.info("Netty server (HTTP " + port + " [" + primaryListeners + "], HTTPS " + sslPort + " [" + tlsListeners + "]) startup in " + (System.currentTimeMillis() - start) + " ms");
            } else {
                logger.info("Netty server (" + port + ", " + primaryListeners + " listener" + (primaryListeners > 1 ? "s" : "")
                        + ") startup in " + (System.currentTimeMillis() - start) + " ms");
            }

            // Open the default browser unless default.server.open_browser=false, like HttpServer
            if (Boolean.parseBoolean(settings.getOrDefault("default.server.open_browser", "true"))) {
                getContext().setAttribute("--url", "http://localhost:" + this.port);
                ApplicationManager.call("open", getContext(), Action.Mode.CLI);
            }

            // Keep the server running
            logger.info("Server is running. Press Ctrl+C to stop.");

            // Wait until the server socket is closed.
            future.channel().closeFuture().sync();
        } catch (Exception e) {
            closeServerChannels();
            if (sessionListener != null) {
                SessionManager.getInstance().removeListener(sessionListener);
                sessionListener = null;
            }
            throw new ApplicationException(e.getMessage(), e.getCause());
        }
    }

    /**
     * Reads the {@code server.compression.*} settings and returns a factory for the per-channel
     * {@link HttpResponseCompressor}, or {@code null} when compression is off. Invalid values fail
     * here, at startup, rather than on the first connection.
     */
    static Supplier<HttpResponseCompressor> compressorFactory(Configuration<String> settings) {
        if (!Boolean.parseBoolean(settings.getOrDefault(COMPRESSION_ENABLED_KEY, "false").trim())) {
            return null;
        }
        int level = intSetting(settings, COMPRESSION_LEVEL_KEY, HttpResponseCompressor.DEFAULT_LEVEL);
        int minLength = intSetting(settings, COMPRESSION_MIN_LENGTH_KEY, HttpResponseCompressor.DEFAULT_MIN_LENGTH);
        boolean brotliWanted = Boolean.parseBoolean(settings.getOrDefault(COMPRESSION_BROTLI_ENABLED_KEY, "true").trim());
        int brotliQuality = brotliWanted
                ? intSetting(settings, COMPRESSION_BROTLI_QUALITY_KEY, HttpResponseCompressor.DEFAULT_BROTLI_QUALITY)
                : HttpResponseCompressor.BROTLI_DISABLED;
        int brotliWindow = intSetting(settings, COMPRESSION_BROTLI_WINDOW_KEY, HttpResponseCompressor.DEFAULT_BROTLI_WINDOW);
        new HttpResponseCompressor(level, brotliQuality, brotliWindow, minLength); // validates the arguments

        Logger log = Logger.getLogger(NettyHttpServer.class.getName());
        String brotli;
        if (!brotliWanted) {
            brotli = "br off";
        } else if (HttpResponseCompressor.isBrotliAvailable()) {
            brotli = "br quality " + brotliQuality + " window " + brotliWindow;
        } else {
            brotli = "br unavailable";
            log.info("Brotli is enabled but brotli4j is not on the classpath; add "
                    + "com.aayushatharva.brotli4j:brotli4j to offer br. Serving gzip/deflate only.");
        }
        log.info("Response compression enabled (" + brotli + ", gzip/deflate level " + level
                + ", min " + minLength + " bytes)");
        return () -> new HttpResponseCompressor(level, brotliQuality, brotliWindow, minLength);
    }

    private static int intSetting(Configuration<String> settings, String key, int defaultValue) {
        String value = settings.get(key);
        if (value == null || value.trim().isEmpty()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be an integer: " + value, e);
        }
    }

    private ServerBootstrap createBootstrap(SslContext sslCtx, boolean loggingEnabled, LogLevel logLevel,
                                            int maxContentLength, Supplier<HttpResponseCompressor> compression,
                                            HttpStaticFileHandler sharedStaticHandler,
                                            HttpRequestHandler requestHandler) {
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossgroup, workgroup)
                .channel(useEpoll ? EpollServerSocketChannel.class : NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ChannelPipeline p = ch.pipeline();
                        if (sslCtx != null) {
                            p.addLast(sslCtx.newHandler(ch.alloc()));
                        }
                        if (loggingEnabled) {
                            p.addLast(new LoggingHandler(logLevel));
                        }
                        p.addLast(new HttpServerCodec());
                        if (compression != null) {
                            // Stateful, so one per channel: it pairs each response with its request's Accept-Encoding.
                            p.addLast(compression.get());
                        }
                        p.addLast(new HttpObjectAggregator(maxContentLength));
                        if (sharedStaticHandler != null) {
                            p.addLast(new ChunkedWriteHandler(), sharedStaticHandler);
                        }
                        p.addLast(requestHandler);
                    }
                    // The kernel caps SO_BACKLOG at net.core.somaxconn.
                })
                .option(ChannelOption.SO_BACKLOG, SO_BACKLOG)
                .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.SO_KEEPALIVE, true);
        if (useEpoll) {
            bootstrap.option(EpollChannelOption.SO_REUSEPORT, true);
        }
        return bootstrap;
    }

    private int bindPort(ServerBootstrap bootstrap, int bindPort) throws InterruptedException {
        // With SO_REUSEPORT, bind once per event loop: each bind registers a listening socket on
        // the next loop, and the kernel spreads new connections over all of them.
        // Skip multi-bind for ephemeral port 0 so we don't open multiple distinct random ports.
        int listeners = (useEpoll && bindPort != 0) ? cores : 1;
        for (int i = 0; i < listeners; i++) {
            ChannelFuture bound = bootstrap.bind(bindPort).sync();
            serverChannels.add(bound.channel());
            if (future == null) {
                future = bound;
            }
        }
        return listeners;
    }

    private void closeServerChannels() {
        boolean interrupted = false;
        for (Channel channel : serverChannels) {
            if (channel.isOpen()) {
                if (interrupted) {
                    channel.close();
                } else {
                    try {
                        channel.close().sync();
                    } catch (InterruptedException e) {
                        logger.log(Level.WARNING, "Interrupted while closing channel", e);
                        interrupted = true;
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
        serverChannels.clear();
    }

    @Override
    public void stop() {
        // Close the listening channels first
        closeServerChannels();

        // Long-lived SSE streams hold their own threads; close them with the server.
        SSEPushManager.closeAllIfInitialized();

        if (sessionListener != null) {
            SessionManager.getInstance().removeListener(sessionListener);
            sessionListener = null;
        }

        // Then shutdown event loops and async executor gracefully
        if (bossgroup != workgroup) {
            bossgroup.shutdownGracefully();
        }
        workgroup.shutdownGracefully();
        ServerExecutorFactory.shutdownQuietly(this.asyncExecutor, 5);
        this.asyncExecutor = null;
    }

    private SslContext configureSsl(Configuration<String> settings) throws Exception {
        String certPath = settings.get("ssl.certificate.path");
        String keyPath = settings.get("ssl.key.path");

        SslContextBuilder builder;
        if (certPath != null && !certPath.isEmpty() && keyPath != null && !keyPath.isEmpty()) {
            // Use provided certificate
            builder = SslContextBuilder.forServer(
                    new File(certPath),
                    new File(keyPath)
            );
        } else {
            // Fall back to self-signed certificate
            logger.warning("Using self-signed certificate. " +
                    "Configure ssl.certificate.path and ssl.key.path for production.");
            X509Bundle ssc = new CertificateBuilder()
                    .subject("CN=localhost")
                    .addSanDnsName("localhost")
                    .setIsCertificateAuthority(true)
                    .buildSelfSigned();
            builder = SslContextBuilder.forServer(
                    ssc.getKeyPair().getPrivate(),
                    ssc.getCertificatePath()
            );
        }

        SslProvider provider = OpenSsl.isAvailable() ? SslProvider.OPENSSL : SslProvider.JDK;
        if (provider == SslProvider.OPENSSL) {
            logger.info("Using native OpenSSL/BoringSSL provider for TLS.");
        } else {
            logger.warning("Native OpenSSL/BoringSSL unavailable, falling back to JDK SSL provider: "
                    + OpenSsl.unavailabilityCause());
        }

        return builder
                .sslProvider(provider)
                .protocols(TLS_PROTOCOLS)
                .ciphers(TLS_CIPHERS)
                .sessionCacheSize(SSL_SESSION_CACHE_SIZE)
                .build();
    }

    @Action(value = "error", description = "Error page")
    public Object exceptionCaught(Request request, Response response) throws ApplicationException {
        Reforward reforward = new Reforward(request, response);
        this.setVariable("from", reforward.getFromURL());

        Session session = request.getSession();
        if (session.getAttribute("error") != null) {
            ApplicationException exception = (ApplicationException) session.getAttribute("error");

            String message = exception.getRootCause().getMessage();
            this.setVariable("exception.message", Objects.requireNonNullElse(message, "Unknown error"));

            StackTraceElement[] stackTrace = exception.getStackTrace();
            StringBuilder builder = new StringBuilder();
            builder.append(exception).append("\n");
            for (StackTraceElement stackTraceElement : stackTrace) {
                builder.append(stackTraceElement.toString()).append("\n");
            }
            logger.severe(builder.toString());

            return this.getVariable("exception.message").getValue().toString();
        } else {
            reforward.forward();
        }

        return "This request is forbidden!";
    }

}

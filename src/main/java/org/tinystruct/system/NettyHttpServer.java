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
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.codec.http2.CleartextHttp2ServerUpgradeHandler;
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2ServerUpgradeCodec;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.util.AsciiString;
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
 *   <li>server.h2.port / --h2-port: HTTPS port that negotiates HTTP/2 or HTTP/1.1 through ALPN
 *       (default: off). The --ssl-port listener keeps HTTP/1.1 only.</li>
 *   <li>server.h2c.port / --h2c-port: cleartext port that serves HTTP/2 with prior knowledge,
 *       HTTP/2 through an {@code Upgrade: h2c} request, and plain HTTP/1.1 (default: off)</li>
 *   <li>server.h2.max_concurrent_streams: SETTINGS_MAX_CONCURRENT_STREAMS sent to HTTP/2 clients (default: 256)</li>
 * </ul>
 * HTTP/2 streams run through the same handlers as HTTP/1.1 requests: static files, compression
 * and the application's actions behave the same on either protocol.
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
    static final String H2_PORT_KEY = "server.h2.port";
    static final String H2C_PORT_KEY = "server.h2c.port";
    static final String H2_MAX_STREAMS_KEY = "server.h2.max_concurrent_streams";
    static final int DEFAULT_H2_MAX_STREAMS = 256;
    private int port = 8080;
    private int sslPort = -1;
    private int h2Port = -1;
    private int h2cPort = -1;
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
            @Argument(key = "h2-port", description = "HTTPS port negotiating HTTP/2 or HTTP/1.1 via ALPN"),
            @Argument(key = "h2c-port", description = "Cleartext port serving HTTP/2 (prior knowledge or Upgrade: h2c) and HTTP/1.1"),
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
        if (this.getConfiguration().get(H2_PORT_KEY) != null && !this.getConfiguration().get(H2_PORT_KEY).trim().isEmpty()) {
            h2Port = Integer.parseInt(this.getConfiguration().get(H2_PORT_KEY).trim());
        }
        if (this.getConfiguration().get(H2C_PORT_KEY) != null && !this.getConfiguration().get(H2C_PORT_KEY).trim().isEmpty()) {
            h2cPort = Integer.parseInt(this.getConfiguration().get(H2C_PORT_KEY).trim());
        }

        if (getContext() != null) {
            if (getContext().getAttribute("--server-port") != null && !getContext().getAttribute("--server-port").toString().trim().isEmpty()) {
                this.port = Integer.parseInt(getContext().getAttribute("--server-port").toString());
            }

            if (getContext().getAttribute("--ssl-port") != null && !getContext().getAttribute("--ssl-port").toString().trim().isEmpty()) {
                this.sslPort = Integer.parseInt(getContext().getAttribute("--ssl-port").toString().trim());
            }

            if (getContext().getAttribute("--h2-port") != null && !getContext().getAttribute("--h2-port").toString().trim().isEmpty()) {
                this.h2Port = Integer.parseInt(getContext().getAttribute("--h2-port").toString().trim());
            }

            if (getContext().getAttribute("--h2c-port") != null && !getContext().getAttribute("--h2c-port").toString().trim().isEmpty()) {
                this.h2cPort = Integer.parseInt(getContext().getAttribute("--h2c-port").toString().trim());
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
            for (String key : new String[]{"server.static.enabled", "server.static.dir", "server.static.dirs",
                    "server.static.prefix", "server.static.precompressed"}) {
                String value = getConfiguration().get(key);
                if (value != null && !value.trim().isEmpty()) {
                    settings.set(key, value.trim());
                }
            }
            for (String key : new String[]{COMPRESSION_ENABLED_KEY, COMPRESSION_LEVEL_KEY, COMPRESSION_MIN_LENGTH_KEY,
                    COMPRESSION_BROTLI_ENABLED_KEY, COMPRESSION_BROTLI_QUALITY_KEY, COMPRESSION_BROTLI_WINDOW_KEY,
                    H2_MAX_STREAMS_KEY}) {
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
            final SslContext sslCtx = (dualPortTls || SSL) ? configureSsl(settings, false) : null;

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
                String precompressed = settings.getOrDefault("server.static.precompressed", HttpStaticFileHandler.DEFAULT_PRECOMPRESSED);
                sharedStaticHandler = new HttpStaticFileHandler(staticBaseDirs,
                        settings.get("server.static.prefix"),
                        "none".equalsIgnoreCase(precompressed.trim()) ? null : precompressed);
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

            final Pipelines pipelines = new Pipelines(loggingEnabled, logLevel, maxContentLength, compression,
                    sharedStaticHandler, intSetting(settings, H2_MAX_STREAMS_KEY, DEFAULT_H2_MAX_STREAMS));

            // Bind primary port (plain HTTP in dual-port mode, or HTTPS in legacy -Dssl mode).
            final SslContext primarySslCtx = dualPortTls ? null : sslCtx;
            final HttpRequestHandler primaryHandler = new HttpRequestHandler(getConfiguration(), asyncExecutor, primarySslCtx != null);
            int primaryListeners = bindPort(createBootstrap(ch -> pipelines.http1(ch, primarySslCtx, primaryHandler)), port);
            StringBuilder listeners = new StringBuilder("HTTP").append(primarySslCtx != null ? "S " : " ")
                    .append(port).append(" [").append(primaryListeners).append(']');

            // In dual-port mode, bind HTTPS on sslPort sharing the exact same event loop group and allocator.
            if (dualPortTls && sslCtx != null) {
                final HttpRequestHandler tlsHandler = new HttpRequestHandler(getConfiguration(), asyncExecutor, true);
                int tlsListeners = bindPort(createBootstrap(ch -> pipelines.http1(ch, sslCtx, tlsHandler)), sslPort);
                listeners.append(", HTTPS ").append(sslPort).append(" [").append(tlsListeners).append(']');
            }

            // HTTP/2 over TLS: its own context, since only this port advertises h2 in ALPN.
            if (h2Port > 0) {
                final SslContext h2SslCtx = configureSsl(settings, true);
                final HttpRequestHandler h2Handler = new HttpRequestHandler(getConfiguration(), asyncExecutor, true);
                int h2Listeners = bindPort(createBootstrap(ch -> pipelines.alpn(ch, h2SslCtx, h2Handler)), h2Port);
                listeners.append(", h2 ").append(h2Port).append(" [").append(h2Listeners).append(']');
            }

            // HTTP/2 cleartext (prior knowledge or Upgrade: h2c) and HTTP/1.1 on one port.
            if (h2cPort > 0) {
                final HttpRequestHandler h2cHandler = new HttpRequestHandler(getConfiguration(), asyncExecutor, false);
                int h2cListeners = bindPort(createBootstrap(ch -> pipelines.h2c(ch, h2cHandler)), h2cPort);
                listeners.append(", h2c ").append(h2cPort).append(" [").append(h2cListeners).append(']');
            }

            logger.info("Netty server (" + listeners + ") startup in " + (System.currentTimeMillis() - start) + " ms");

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

    /**
     * Builds the channel pipelines. HTTP/1.1 connections and HTTP/2 streams end in the same
     * handlers (compression, aggregation, static files, actions), so behaviour does not depend on
     * the protocol: an HTTP/2 stream is turned into HTTP/1.x objects by
     * {@link Http2StreamFrameToHttpObjectCodec} in its own child channel.
     */
    static final class Pipelines {
        private final boolean loggingEnabled;
        private final LogLevel logLevel;
        private final int maxContentLength;
        private final Supplier<HttpResponseCompressor> compression;
        private final HttpStaticFileHandler staticHandler;
        private final int maxConcurrentStreams;

        Pipelines(boolean loggingEnabled, LogLevel logLevel, int maxContentLength,
                  Supplier<HttpResponseCompressor> compression, HttpStaticFileHandler staticHandler,
                  int maxConcurrentStreams) {
            if (maxConcurrentStreams < 1) {
                throw new IllegalArgumentException(H2_MAX_STREAMS_KEY + " must be at least 1: " + maxConcurrentStreams);
            }
            this.loggingEnabled = loggingEnabled;
            this.logLevel = logLevel;
            this.maxContentLength = maxContentLength;
            this.compression = compression;
            this.staticHandler = staticHandler;
            this.maxConcurrentStreams = maxConcurrentStreams;
        }

        /** HTTP/1.1, optionally over TLS. */
        void http1(Channel ch, SslContext sslCtx, HttpRequestHandler requestHandler) {
            ChannelPipeline p = ch.pipeline();
            if (sslCtx != null) {
                p.addLast(sslCtx.newHandler(ch.alloc()));
            }
            addLogging(p);
            p.addLast(new HttpServerCodec());
            addHttpHandlers(p, requestHandler);
        }

        /** TLS with ALPN: HTTP/2 when the client offers h2, HTTP/1.1 otherwise. */
        void alpn(Channel ch, SslContext sslCtx, HttpRequestHandler requestHandler) {
            ChannelPipeline p = ch.pipeline();
            p.addLast(sslCtx.newHandler(ch.alloc()));
            addLogging(p);
            p.addLast(new ApplicationProtocolNegotiationHandler(ApplicationProtocolNames.HTTP_1_1) {
                @Override
                protected void configurePipeline(ChannelHandlerContext ctx, String protocol) {
                    if (ApplicationProtocolNames.HTTP_2.equals(protocol)) {
                        ctx.pipeline().addLast(newFrameCodec(), newMultiplexHandler(requestHandler));
                    } else if (ApplicationProtocolNames.HTTP_1_1.equals(protocol)) {
                        ctx.pipeline().addLast(new HttpServerCodec());
                        addHttpHandlers(ctx.pipeline(), requestHandler);
                    } else {
                        throw new IllegalStateException("Unsupported application protocol: " + protocol);
                    }
                }
            });
        }

        /**
         * Cleartext port: an HTTP/2 connection preface switches to HTTP/2 at once (prior knowledge),
         * an {@code Upgrade: h2c} request switches after a 101, and anything else is HTTP/1.1.
         */
        void h2c(Channel ch, HttpRequestHandler requestHandler) {
            ChannelPipeline p = ch.pipeline();
            addLogging(p);
            HttpServerCodec sourceCodec = new HttpServerCodec();
            HttpServerUpgradeHandler upgradeHandler = new HttpServerUpgradeHandler(sourceCodec, protocol ->
                    AsciiString.contentEquals(Http2CodecUtil.HTTP_UPGRADE_PROTOCOL_NAME, protocol)
                            ? new Http2ServerUpgradeCodec(newFrameCodec(), newMultiplexHandler(requestHandler))
                            : null, maxContentLength);
            p.addLast(new CleartextHttp2ServerUpgradeHandler(sourceCodec, upgradeHandler,
                    new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel channel) {
                            channel.pipeline().addLast(newFrameCodec(), newMultiplexHandler(requestHandler));
                        }
                    }));
            // HTTP/1.1 handlers; dropped once the connection becomes HTTP/2.
            List<ChannelHandler> http1 = httpHandlers(requestHandler);
            p.addLast(new Http1Remover(http1));
            for (ChannelHandler handler : http1) {
                p.addLast(handler);
            }
        }

        private void addLogging(ChannelPipeline p) {
            if (loggingEnabled) {
                p.addLast(new LoggingHandler(logLevel));
            }
        }

        /** Everything after the HTTP/1.x codec, new instances where a handler holds per-channel state. */
        private List<ChannelHandler> httpHandlers(HttpRequestHandler requestHandler) {
            List<ChannelHandler> handlers = new java.util.ArrayList<>(5);
            if (compression != null) {
                // Stateful, so one per channel: it pairs each response with its request's Accept-Encoding.
                handlers.add(compression.get());
            }
            handlers.add(new HttpObjectAggregator(maxContentLength));
            if (staticHandler != null) {
                handlers.add(new ChunkedWriteHandler());
                handlers.add(staticHandler);
            }
            handlers.add(requestHandler);
            return handlers;
        }

        private void addHttpHandlers(ChannelPipeline p, HttpRequestHandler requestHandler) {
            for (ChannelHandler handler : httpHandlers(requestHandler)) {
                p.addLast(handler);
            }
        }

        private Http2FrameCodec newFrameCodec() {
            return Http2FrameCodecBuilder.forServer()
                    .initialSettings(Http2Settings.defaultSettings().maxConcurrentStreams(maxConcurrentStreams))
                    .build();
        }

        private Http2MultiplexHandler newMultiplexHandler(HttpRequestHandler requestHandler) {
            return new Http2MultiplexHandler(new ChannelInitializer<Http2StreamChannel>() {
                @Override
                protected void initChannel(Http2StreamChannel stream) {
                    ChannelPipeline p = stream.pipeline();
                    p.addLast(new Http2StreamFrameToHttpObjectCodec(true));
                    addHttpHandlers(p, requestHandler);
                }
            });
        }
    }

    /**
     * Removes the HTTP/1.1 handlers of an h2c connection when it switches to HTTP/2, by prior
     * knowledge or by upgrade; HTTP/2 traffic is handled in the stream child channels instead.
     */
    private static final class Http1Remover extends ChannelInboundHandlerAdapter {
        private final List<ChannelHandler> handlers;

        Http1Remover(List<ChannelHandler> handlers) {
            this.handlers = handlers;
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt instanceof CleartextHttp2ServerUpgradeHandler.PriorKnowledgeUpgradeEvent
                    || evt instanceof HttpServerUpgradeHandler.UpgradeEvent) {
                ChannelPipeline p = ctx.pipeline();
                for (ChannelHandler handler : handlers) {
                    if (p.context(handler) != null) {
                        p.remove(handler);
                    }
                }
                p.remove(this);
            }
            super.userEventTriggered(ctx, evt);
        }
    }

    private ServerBootstrap createBootstrap(java.util.function.Consumer<SocketChannel> pipeline) {
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossgroup, workgroup)
                .channel(useEpoll ? EpollServerSocketChannel.class : NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        pipeline.accept(ch);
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

    /**
     * @param http2 advertise {@code h2} and {@code http/1.1} through ALPN; without it no ALPN is
     *              configured, so the listener stays HTTP/1.1 only
     */
    private SslContext configureSsl(Configuration<String> settings, boolean http2) throws Exception {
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

        if (http2) {
            // A client that offers neither protocol gets no ALPN answer (NO_ADVERTISE) and HTTP/1.1.
            builder.applicationProtocolConfig(new ApplicationProtocolConfig(
                    ApplicationProtocolConfig.Protocol.ALPN,
                    ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                    ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                    ApplicationProtocolNames.HTTP_2,
                    ApplicationProtocolNames.HTTP_1_1));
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

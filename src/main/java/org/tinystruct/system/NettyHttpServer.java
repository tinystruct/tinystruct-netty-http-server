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
import io.netty.channel.*;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import io.netty.handler.stream.ChunkedWriteHandler;
import org.tinystruct.AbstractApplication;
import org.tinystruct.ApplicationException;
import org.tinystruct.handler.HttpRequestHandler;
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
import java.util.Objects;
import java.util.concurrent.ExecutorService;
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
    private final EventLoopGroup bossgroup;
    private final EventLoopGroup workgroup;
    private final Logger logger = Logger.getLogger(NettyHttpServer.class.getName());
    private ExecutorService asyncExecutor;
    private int port = 8080;
    private int maxContentLength = MAX_CONTENT_LENGTH;
    private ChannelFuture future;
    private SessionListener sessionListener;

    public NettyHttpServer() {
        if (Epoll.isAvailable()) {
            this.bossgroup = new EpollEventLoopGroup(1);
            this.workgroup = new EpollEventLoopGroup();
        } else {
            this.bossgroup = new NioEventLoopGroup(1);
            this.workgroup = new NioEventLoopGroup();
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
            @Argument(key = "max-content-length", description = "Max content length"),
            @Argument(key = "http.proxyHost", description = "Proxy host for http"),
            @Argument(key = "http.proxyPort", description = "Proxy port for http"),
            @Argument(key = "https.proxyHost", description = "Proxy host for https"),
            @Argument(key = "https.proxyPort", description = "Proxy port for https"),
            @Argument(key = "logging.enabled", description = "Enable Netty logging (default: false)"),
            @Argument(key = "logging.level", description = "Netty logging level (TRACE, DEBUG, INFO, WARN, ERROR) (default: INFO)"),
            @Argument(key = "server-virtual-threads", description = "Enable virtual threads for async actions (Java 21+, default: false)")
    }, example = "bin/dispatcher start --import org.tinystruct.system.NettyHttpServer --server-port 777", mode = Action.Mode.CLI)
    @Override
    public void start() throws ApplicationException {
        if (this.getConfiguration().get("server.port") != null && !this.getConfiguration().get("server.port").trim().isEmpty()) {
            port = Integer.parseInt(this.getConfiguration().get("server.port"));
        }

        if (getContext() != null) {
            if (getContext().getAttribute("--server-port") != null && !getContext().getAttribute("--server-port").toString().trim().isEmpty()) {
                this.port = Integer.parseInt(getContext().getAttribute("--server-port").toString());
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
        }
        this.asyncExecutor = ServerExecutorFactory.createServerExecutor(
                settings, 0, "tinystruct-netty-async-", false);
        // Add LoggingHandler only if logging is enabled in configuration
        final boolean loggingEnabled = Boolean.parseBoolean(settings.getOrDefault("logging.enabled", "false"));
        if (!loggingEnabled) {
            logger.info("Netty channel logging is disabled. Set logging.enabled=true to enable.");
        }
        long start = System.currentTimeMillis();
        try {
            // Configure SSL.
            final SslContext sslCtx;
            if (SSL) {
                sslCtx = configureSsl(settings);
            } else {
                sslCtx = null;
            }

            final int maxContentLength = this.maxContentLength;
            String staticDirConfig = settings.get("server.static.dirs");
            if (staticDirConfig == null || staticDirConfig.trim().isEmpty()) {
                staticDirConfig = settings.getOrDefault("server.static.dir", HttpStaticFileHandler.DEFAULT_STATIC_DIR);
            }
            final String staticDir = staticDirConfig;
            ServerBootstrap bootstrap = new ServerBootstrap().group(bossgroup, workgroup).channel(Epoll.isAvailable() ? EpollServerSocketChannel.class : NioServerSocketChannel.class).childHandler(new ChannelInitializer<SocketChannel>() {
                @Override
                public void initChannel(SocketChannel ch) {
                    ChannelPipeline p = ch.pipeline();
                    if (sslCtx != null) {
                        p.addLast(sslCtx.newHandler(ch.alloc()));
                    }

                    // Add LoggingHandler only if logging is enabled in configuration
                    if (loggingEnabled) {
                        // Get log level from configuration or default to INFO
                        String logLevelStr = settings.getOrDefault("logging.level", "INFO");
                        LogLevel logLevel;
                        try {
                            logLevel = LogLevel.valueOf(logLevelStr);
                        } catch (IllegalArgumentException e) {
                            logger.warning("Invalid log level: " + logLevelStr + ", using INFO");
                            logLevel = LogLevel.INFO;
                        }
                        p.addLast(new LoggingHandler(logLevel));
                    }

                    // Only files under server.static.dir (default: ./static) are served statically.
                    p.addLast(new HttpServerCodec(), new HttpObjectAggregator(maxContentLength), new ChunkedWriteHandler(), new HttpStaticFileHandler(staticDir), new HttpRequestHandler(getConfiguration(), asyncExecutor));
                }
            }).option(ChannelOption.SO_BACKLOG, 1024).option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 1000).childOption(ChannelOption.SO_KEEPALIVE, false).childOption(ChannelOption.TCP_NODELAY, true);

            // Drop the per-session application clones when a session ends.
            this.sessionListener = event -> {
                if (event.getType() == SessionEvent.Type.DESTROYED && event.getSession() != null) {
                    Container.getInstance().removeContext(event.getSession().getId());
                }
            };
            SessionManager.getInstance().addListener(this.sessionListener);

            // Bind and start to accept incoming connections.
            future = bootstrap.bind(port).sync();
            logger.info("Netty server (" + port + ") startup in " + (System.currentTimeMillis() - start) + " ms");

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
            throw new ApplicationException(e.getMessage(), e.getCause());
        }
    }

    @Override
    public void stop() {
        // Close the channel first
        if (future != null && future.channel().isOpen()) {
            try {
                future.channel().close().sync();
            } catch (InterruptedException e) {
                logger.log(Level.WARNING, "Interrupted while closing channel", e);
                Thread.currentThread().interrupt();
            }
        }

        // Long-lived SSE streams hold their own threads; close them with the server.
        SSEPushManager.closeAllIfInitialized();

        if (sessionListener != null) {
            SessionManager.getInstance().removeListener(sessionListener);
            sessionListener = null;
        }

        // Then shutdown event loops and async executor gracefully
        bossgroup.shutdownGracefully();
        workgroup.shutdownGracefully();
        ServerExecutorFactory.shutdownQuietly(this.asyncExecutor, 5);
        this.asyncExecutor = null;
    }

    private SslContext configureSsl(Configuration<String> settings) throws Exception {
        if (!SSL) {
            return null;
        }

        String certPath = settings.get("ssl.certificate.path");
        String keyPath = settings.get("ssl.key.path");

        if (!certPath.isEmpty() && !keyPath.isEmpty()) {
            // Use provided certificate
            return SslContextBuilder.forServer(
                    new File(certPath),
                    new File(keyPath)
            ).build();
        } else {
            // Fall back to self-signed certificate
            logger.warning("Using self-signed certificate. " +
                    "Configure ssl.certificate.path and ssl.key.path for production.");
            SelfSignedCertificate ssc = new SelfSignedCertificate();
            return SslContextBuilder.forServer(
                    ssc.certificate(),
                    ssc.privateKey()
            ).build();
        }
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

package org.tinystruct.handler;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.MalformedJwtException;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http.multipart.DiskAttribute;
import io.netty.handler.codec.http.multipart.DiskFileUpload;
import io.netty.util.AsciiString;
import io.netty.util.AttributeKey;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import org.tinystruct.ApplicationContext;
import org.tinystruct.ApplicationException;
import org.tinystruct.application.ActionRegistry;
import org.tinystruct.application.Context;
import org.tinystruct.application.Variables;
import org.tinystruct.data.component.Builder;
import org.tinystruct.http.*;
import org.tinystruct.http.Cookie;
import org.tinystruct.http.security.JWTManager;
import org.tinystruct.http.security.TokenGuard;

import org.tinystruct.system.ApplicationManager;
import org.tinystruct.system.Configuration;
import org.tinystruct.system.Language;
import org.tinystruct.system.Settings;
import org.tinystruct.system.annotation.Action;
import org.tinystruct.system.annotation.Action.Mode;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.logging.Level;
import java.util.logging.Logger;

import static io.netty.buffer.Unpooled.copiedBuffer;
import static io.netty.handler.codec.http.HttpResponseStatus.OK;
import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;
import static org.tinystruct.Application.LANGUAGE;
import static org.tinystruct.http.Constants.*;

@ChannelHandler.Sharable
public class HttpRequestHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final AsciiString ACCESS_CONTROL_EXPOSE_HEADERS = AsciiString.cached("Access-Control-Expose-Headers");
    private static final AsciiString CONTENT_TYPE_HTML_UTF8 = AsciiString.cached("text/html; charset=UTF-8");
    private static final AsciiString CONTENT_TYPE_TEXT_UTF8 = AsciiString.cached("text/plain; charset=UTF-8");
    private static final AsciiString CONTENT_TYPE_JSON_UTF8 = AsciiString.cached("application/json; charset=UTF-8");
    private static final AsciiString VARY_ORIGIN = AsciiString.cached("Origin");
    private static final AsciiString TRUE_VALUE = AsciiString.cached("true");
    /** Cached wildcard CORS origin value to avoid repeated header-value encoding. */
    private static final AsciiString STAR_VALUE = AsciiString.cached("*");
    /**
     * Header factory for responses. Validation stays on: actions set headers through
     * {@link ResponseBuilder#addHeader} and {@code sendRedirect}, often with values derived from
     * the request, and validation is what rejects a CR/LF that would inject headers or split the
     * response.
     */
    private static final HttpHeadersFactory RESPONSE_HEADERS_FACTORY = DefaultHttpHeadersFactory.headersFactory();
    private static final AttributeKey<PendingResponses> PENDING =
            AttributeKey.valueOf(HttpRequestHandler.class, "pendingResponses");

    static {
        DiskFileUpload.deleteOnExitTemporaryFile = true; // should delete file
        // on exit (in normal
        // exit)
        DiskFileUpload.baseDirectory = null; // system temp directory
        DiskAttribute.deleteOnExitTemporaryFile = true; // should delete file on
        // exit (in normal exit)
        DiskAttribute.baseDirectory = null; // system temp directory
    }

    private static final Logger logger = Logger.getLogger(HttpRequestHandler.class.getName());
    private final Configuration<String> configuration;
    private final boolean isSettingsConfig;
    private final ExecutorService asyncExecutor;
    private final boolean tls;
    private volatile ConfigSnapshot configSnapshot;

    /**
     * Immutable snapshot of hot-path server configuration derived from {@link Configuration}.
     * Refreshed automatically whenever {@link Settings#version()} advances, replacing ~10
     * per-request property map lookups and string splits with a single volatile version check.
     */
    private static final class ConfigSnapshot {
        final long version;
        final String allowedOrigins;
        final String[] allowedOriginList;
        final boolean allowCredentials;
        final CharSequence exposeHeaders;
        final String serverName;
        final String[] allowedServerNames;
        final boolean sslEnabled;
        final boolean urlRewriteEnabled;
        final String urlPrefix;
        final String defaultHostname;
        final String defaultHomePage;
        final String language;

        ConfigSnapshot(Configuration<String> cfg, long version) {
            this.version = version;
            String origins = cfg.get("cors.allowed.origins");
            this.allowedOrigins = (origins != null && !origins.trim().isEmpty()) ? origins.trim() : null;
            if (this.allowedOrigins != null && !"*".equals(this.allowedOrigins)) {
                String[] parts = this.allowedOrigins.split(",");
                for (int i = 0; i < parts.length; i++) {
                    parts[i] = parts[i].trim();
                }
                this.allowedOriginList = parts;
            } else {
                this.allowedOriginList = null;
            }
            this.allowCredentials = "true".equalsIgnoreCase(cfg.get("cors.allow.credentials"));
            String expose = cfg.get("cors.exposed.headers");
            this.exposeHeaders = (expose == null || expose.isEmpty()) ? AsciiString.EMPTY_STRING : AsciiString.cached(expose);
            String srvName = cfg.get("server.name");
            if (srvName != null && !srvName.trim().isEmpty()) {
                this.serverName = srvName.trim();
                String[] names = this.serverName.split(",");
                for (int i = 0; i < names.length; i++) {
                    names[i] = names[i].trim();
                }
                this.allowedServerNames = names;
            } else {
                this.serverName = null;
                this.allowedServerNames = null;
            }
            this.sslEnabled = Boolean.parseBoolean(cfg.getOrDefault("ssl.enabled", "false"));
            String rewrite = cfg.get("default.url_rewrite");
            this.urlRewriteEnabled = "enabled".equalsIgnoreCase(rewrite);
            this.urlPrefix = (rewrite != null && !this.urlRewriteEnabled) ? "/?q=" : "/";
            String defHost = cfg.get("default.hostname");
            this.defaultHostname = (defHost != null && defHost.length() > 3) ? defHost : null;
            this.defaultHomePage = cfg.getOrDefault("default.home.page", "say/Praise the Lord.");
            this.language = cfg.get("language");
        }
    }

    /**
     * Returns an up-to-date {@link ConfigSnapshot}, rebuilding it only when the backing
     * {@link Settings} version has changed since the last request.
     *
     * @return current immutable configuration snapshot
     */
    private ConfigSnapshot currentConfig() {
        if (!isSettingsConfig) {
            return new ConfigSnapshot(configuration, -1L);
        }
        long v = Settings.version();
        ConfigSnapshot snap = this.configSnapshot;
        if (snap == null || snap.version != v) {
            snap = new ConfigSnapshot(configuration, v);
            this.configSnapshot = snap;
        }
        return snap;
    }

    public HttpRequestHandler(Configuration<String> configuration) {
        this(configuration, null, false);
    }

    public HttpRequestHandler(Configuration<String> configuration, ExecutorService asyncExecutor) {
        this(configuration, asyncExecutor, false);
    }

    public HttpRequestHandler(Configuration<String> configuration, ExecutorService asyncExecutor, boolean tls) {
        this.configuration = configuration;
        this.isSettingsConfig = configuration instanceof Settings;
        this.asyncExecutor = asyncExecutor;
        this.tls = tls;
        if (this.isSettingsConfig) {
            this.configSnapshot = new ConfigSnapshot(configuration, Settings.version());
        }
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest original) {
        // HTTP/1.1 answers requests in order. While an earlier request on this connection is still
        // waiting for its response (async or deferred action), later ones wait here instead of
        // answering first. HttpContentEncoder pairs responses with requests in the same order.
        PendingResponses pending = pendingOf(ctx);
        if (pending != null && pending.inFlight) {
            pending.enqueue(original.retain());
            ctx.channel().config().setAutoRead(false); // stop reading until the backlog drains
            return;
        }
        process(ctx, original);
    }

    private void process(ChannelHandlerContext ctx, FullHttpRequest original) {
        // Event-loop threads serve many connections, so request-scoped template variables must
        // never survive a request (or be inherited from a previous one).
        Variables.clear();
        try {
            handle(ctx, original);
        } catch (RuntimeException e) {
            // Never leave the client waiting: answer 500 and close, as the connection state
            // after a failure part-way through is unknown.
            logger.log(Level.SEVERE, "Unhandled error processing " + original.method() + " " + original.uri(), e);
            if (ctx.channel() != null && ctx.channel().isActive()) {
                ByteBuf content = copiedBuffer("Internal Server Error", CharsetUtil.UTF_8);
                FullHttpResponse error = new DefaultFullHttpResponse(HTTP_1_1, HttpResponseStatus.INTERNAL_SERVER_ERROR, content);
                error.headers().set(HttpHeaderNames.CONTENT_TYPE, CONTENT_TYPE_TEXT_UTF8);
                error.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
                ctx.writeAndFlush(error).addListener(ChannelFutureListener.CLOSE);
            }
        } finally {
            Variables.clear();
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        // Resets and broken pipes are the client going away, not a server fault.
        if (cause instanceof java.io.IOException) {
            logger.log(Level.FINE, "Connection closed by peer: " + cause.getMessage());
        } else {
            logger.log(Level.WARNING, "Channel error", cause);
        }
        ctx.close();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        PendingResponses pending = pendingOf(ctx);
        if (pending != null) {
            // An in-flight deferred stage is left alone: it belongs to the application and may be
            // shared with other requests, so cancelling it here would fail them too. When it
            // completes, writeDeferred sees the inactive channel and only releases the request.
            if (pending.queued != null) {
                FullHttpRequest queued;
                while ((queued = pending.queued.poll()) != null) {
                    ReferenceCountUtil.safeRelease(queued);
                }
            }
        }
        super.channelInactive(ctx);
    }

    /**
     * Per-connection ordering state, created on the first async or deferred response. Only the
     * channel's event loop touches it. The pipelined request queue is allocated lazily so
     * non-pipelined async connections (e.g. tens of thousands of concurrent /delay requests)
     * do not pay per-connection ArrayDeque allocations.
     */
    private static final class PendingResponses {
        boolean inFlight;
        ArrayDeque<FullHttpRequest> queued;

        /** Lazily allocates the backlog queue and appends a retained pipelined request. */
        void enqueue(FullHttpRequest req) {
            if (queued == null) {
                queued = new ArrayDeque<>(4);
            }
            queued.add(req);
        }
    }

    private static PendingResponses pendingOf(ChannelHandlerContext ctx) {
        Channel channel = ctx.channel();
        return channel != null ? channel.attr(PENDING).get() : null;
    }

    /**
     * Marks the connection as waiting for a response that is written after this read. Must run on
     * the event loop.
     */
    private static PendingResponses markInFlight(ChannelHandlerContext ctx) {
        Channel channel = ctx.channel();
        if (channel == null) {
            return null;
        }
        PendingResponses pending = channel.attr(PENDING).get();
        if (pending == null) {
            pending = new PendingResponses();
            channel.attr(PENDING).set(pending);
        }
        pending.inFlight = true;
        return pending;
    }

    /**
     * Called on the event loop once the in-flight response has been written: answers the requests
     * that arrived meanwhile, in order, and resumes reading when none is left.
     */
    private void resumeAfterInFlight(ChannelHandlerContext ctx) {
        resumeAfterInFlight(ctx, pendingOf(ctx));
    }

    private void resumeAfterInFlight(ChannelHandlerContext ctx, PendingResponses pending) {
        if (pending == null) {
            return;
        }
        pending.inFlight = false;
        ArrayDeque<FullHttpRequest> q = pending.queued;
        if (q == null || q.isEmpty()) {
            if (ctx.channel() != null && ctx.channel().isActive() && !ctx.channel().config().isAutoRead()) {
                ctx.channel().config().setAutoRead(true);
            }
            return;
        }
        boolean processed = false;
        FullHttpRequest next;
        while (!pending.inFlight && (next = q.poll()) != null) {
            processed = true;
            try {
                process(ctx, next);
            } finally {
                ReferenceCountUtil.safeRelease(next);
            }
        }
        if (processed) {
            ctx.flush(); // no channelReadComplete follows, so flush what the drained requests wrote
        }
        if (!pending.inFlight && q.isEmpty() && ctx.channel().isActive()
                && !ctx.channel().config().isAutoRead()) {
            ctx.channel().config().setAutoRead(true);
        }
    }

    private void resumeAfterInFlightLater(ChannelHandlerContext ctx) {
        if (ctx.executor().inEventLoop()) {
            resumeAfterInFlight(ctx);
            return;
        }
        try {
            ctx.executor().execute(() -> resumeAfterInFlight(ctx));
        } catch (RejectedExecutionException e) {
            // Event loop shutting down: the channel closes and channelInactive releases the backlog.
            logger.log(Level.FINE, "Event loop rejected resume task", e);
        }
    }

    private void handle(ChannelHandlerContext ctx, FullHttpRequest original) {
        final ConfigSnapshot cfg = currentConfig();
        String origin = original.headers().get(HttpHeaderNames.ORIGIN);
        // Allow origins: prefer explicit setting, otherwise echo Origin or wildcard
        CharSequence allowOrigin = getAllowOrigin(cfg, origin);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HTTP_1_1, OK, Unpooled.EMPTY_BUFFER, RESPONSE_HEADERS_FACTORY.newHeaders(), EmptyHttpHeaders.INSTANCE);
        HttpHeaders respHeaders = response.headers();
        if (allowOrigin != null) {
            respHeaders.set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, allowOrigin);
        }
        // Make responses vary by Origin when echoing it
        if (origin != null) {
            respHeaders.set(HttpHeaderNames.VARY, VARY_ORIGIN);
        }

        // Allow credentials if explicitly enabled in settings
        if (cfg.allowCredentials) {
            respHeaders.set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_CREDENTIALS, TRUE_VALUE);
        }

        // Expose specific response headers for clients to read (configure via cors.exposed.headers)
        respHeaders.set(ACCESS_CONTROL_EXPOSE_HEADERS, cfg.exposeHeaders);

        // Handle CORS preflight (OPTIONS) requests up-front: these have no body.
        if (original.method() == HttpMethod.OPTIONS) {
            // CORS preflight handling with configurability
            String acrMethod = original.headers().get(HttpHeaderNames.ACCESS_CONTROL_REQUEST_METHOD);
            String acrHeaders = original.headers().get(HttpHeaderNames.ACCESS_CONTROL_REQUEST_HEADERS);

            // Allow methods: prefer configured list, otherwise echo requested or use
            // sensible defaults
            String allowMethods = configuration.getOrDefault("cors.allowed.methods",
                    acrMethod != null ? acrMethod : "GET,POST,PUT,DELETE,OPTIONS,PATCH");
            respHeaders.set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_METHODS, allowMethods);

            // Allow headers: prefer configured list, otherwise echo requested or common headers
            String allowHeaders = configuration.getOrDefault("cors.allowed.headers", acrHeaders != null ? acrHeaders : "Content-Type,Authorization");
            respHeaders.set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_HEADERS, allowHeaders);

            // Cache the preflight response for a configurable duration (seconds)
            String maxAge = configuration.getOrDefault("cors.preflight.maxage", "3600");
            respHeaders.set(HttpHeaderNames.ACCESS_CONTROL_MAX_AGE, maxAge);

            response.setStatus(HttpResponseStatus.NO_CONTENT);
            respHeaders.remove(HttpHeaderNames.CONTENT_LENGTH);
            ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
            return;
        }

        // Enforce server name restriction if configured
        if (cfg.allowedServerNames != null) {
            String hostHeader = original.headers().get(HttpHeaderNames.HOST);
            boolean hostAllowed = false;
            if (hostHeader != null) {
                for (String allowed : cfg.allowedServerNames) {
                    if (hostHeader.equalsIgnoreCase(allowed)) {
                        hostAllowed = true;
                        break;
                    }
                }
            }
            if (!hostAllowed) {
                logger.warning("Rejected request: Host header '" + hostHeader + "' does not match any configured server.name '" + cfg.serverName + "'");
                sendErrorResponse(ctx, response, "Bad Request: Invalid server name.", allowOrigin);
                return;
            }
        }

        // Decide whether to close the connection or not.
        boolean keepAlive = HttpUtil.isKeepAlive(original);
        boolean ssl = this.tls || cfg.sslEnabled;

        RequestBuilder request = new RequestBuilder(original, ssl);
        ApplicationContext context = new ApplicationContext();
        // Reserve the session id lazily: only requests that actually read context.getId()
        // (e.g. template applications, SSE, or actions inspecting context id) or call
        // request.getSession() pay the cost of generating a cryptographic random id.
        context.setIdSupplier(request::sessionId);

        // Compute CORS headers FIRST — they must be present on every response,
        // including error responses returned before any further processing.
        ResponseStatus authStatus = authenticateRequest(request, context);
        if (authStatus != ResponseStatus.OK) {
            response.setStatus(HttpResponseStatus.valueOf(authStatus.code()));
            sendErrorResponse(ctx, response, authStatus == ResponseStatus.UNAUTHORIZED ? "Invalid or expired token." : authStatus.toString(), allowOrigin);
            return;
        }
        this.service(ctx, cfg, context, original, request, new ResponseBuilder(response, ctx), keepAlive);
    }

    /**
     * Resolves the {@code Access-Control-Allow-Origin} header value against the cached
     * {@link ConfigSnapshot}, returning a cached {@link AsciiString} wildcard when possible.
     *
     * @param cfg    current configuration snapshot
     * @param origin incoming {@code Origin} request header, or {@code null}
     * @return the allowed origin header value, or {@code null} if the origin is not permitted
     */
    private static CharSequence getAllowOrigin(ConfigSnapshot cfg, String origin) {
        String allowedOrigins = cfg.allowedOrigins;
        if (allowedOrigins == null) {
            return origin != null ? origin : STAR_VALUE;
        }

        if ("*".equals(allowedOrigins)) {
            if (cfg.allowCredentials) {
                return origin != null ? origin : STAR_VALUE;
            }
            return STAR_VALUE;
        }

        if (origin != null && cfg.allowedOriginList != null) {
            for (String allowed : cfg.allowedOriginList) {
                if (origin.equalsIgnoreCase(allowed)) {
                    return origin;
                }
            }
        }

        return null;
    }

    private void service(final ChannelHandlerContext ctx, final ConfigSnapshot cfg, final Context context, final FullHttpRequest rawReq,
                         final Request<FullHttpRequest, InputStream> request,
                         ResponseBuilder response, boolean keepAlive) {
        boolean isRequestBuilder = request instanceof RequestBuilder;
        RequestBuilder reqBuilder = isRequestBuilder ? (RequestBuilder) request : null;
        if (!isRequestBuilder || reqBuilder.hasCliFlagParameters()) {
            String[] parameterNames = request.parameterNames();
            for (String parameter : parameterNames) {
                if (parameter.startsWith("--")) {
                    context.setAttribute(parameter, request.getParameter(parameter));
                }
            }
        }

        String host = rawReq != null
                ? rawReq.headers().get(HttpHeaderNames.HOST)
                : String.valueOf(request.headers().get(Header.HOST));
        // The Host header is client-controlled and ends up in generated links, so accept
        // only a plain host[:port] value; anything else falls back to localhost.
        if (!isValidHost(host)) {
            host = "localhost";
        }
        Object message;
        try {
            if (!isRequestBuilder || reqBuilder.hasParameters()) {
                String lang = request.getParameter("lang");
                if (lang != null && !lang.trim().isEmpty()) {
                    String name = lang.replace('-', '_');

                    if (Language.support(name) && !lang.equalsIgnoreCase(cfg.language)) {
                        context.setAttribute(LANGUAGE, name);
                    }
                }
            }

            String hostName = cfg.defaultHostname != null ? cfg.defaultHostname : host;
            String http_protocol = request.isSecure() ? "https://" : "http://";

            context.setAttribute(HTTP_HOST, http_protocol + hostName + cfg.urlPrefix);
            context.setAttribute(HTTP_REQUEST, request);
            context.setAttribute(HTTP_RESPONSE, response);

            // Check if this is an SSE request
            if (isSSE(request)) {
                handleSSE(ctx, request, response, context);
                return;
            }

            String query = request.query();
            // With clean URLs enabled, /user/42 routes like /?q=user/42 when no q is given.
            if ((query == null || query.isEmpty()) && cfg.urlRewriteEnabled) {
                String path = isRequestBuilder
                        ? reqBuilder.path()
                        : new QueryStringDecoder(request.uri()).path();
                if (path != null && path.length() > 1) {
                    query = path.substring(1);
                }
            }
            final String effectiveQuery;
            final Mode effectiveMode;
            if (query != null && query.length() > 1) {
                effectiveQuery = query;
                effectiveMode = rawReq != null ? modeFromHttpMethod(rawReq.method()) : Mode.fromName(request.method().name());
            } else {
                effectiveQuery = cfg.defaultHomePage;
                effectiveMode = Action.Mode.HTTP_GET;
            }

            if (context.getAttribute("--help") != null) {
                message = ApplicationManager.call(effectiveQuery, context, effectiveMode);
            } else {
                org.tinystruct.application.Action action = ActionRegistry.getInstance().getAction(effectiveQuery, effectiveMode);
                if (action != null && action.isAsync() && this.asyncExecutor != null) {
                    if (rawReq != null) {
                        rawReq.retain();
                    }
                    final org.tinystruct.application.Action resolvedAction = action;
                    final String resolvedHost = host;
                    final ResponseBuilder respBuilder = response;
                    // Later requests on this connection wait until this response is written.
                    final PendingResponses pending = markInFlight(ctx);
                    try {
                        this.asyncExecutor.execute(() -> {
                            Variables.clear();
                            boolean deferred = false;
                            try {
                                Object asyncMessage;
                                try {
                                    asyncMessage = ApplicationManager.execute(resolvedAction, effectiveQuery, context, effectiveMode);
                                    if (asyncMessage instanceof CompletionStage<?>) {
                                        // finishDeferred writes the response and resumes the connection.
                                        deferred = true;
                                        handleDeferred(ctx, pending, rawReq, request, respBuilder, (CompletionStage<?>) asyncMessage, resolvedHost, keepAlive, effectiveQuery);
                                        return;
                                    }
                                    if (asyncMessage == null) {
                                        asyncMessage = "No response retrieved!";
                                    } else if (asyncMessage instanceof Response) {
                                        final Object rawResp = ((Response<?, ?>) asyncMessage).get();
                                        completeAsyncOnEventLoop(ctx, pending, () -> {
                                            if (ctx.channel() == null || ctx.channel().isActive()) {
                                                ChannelFuture future = ctx.writeAndFlush(rawResp);
                                                if (!keepAlive && future != null) {
                                                    future.addListener(ChannelFutureListener.CLOSE);
                                                }
                                            }
                                        });
                                        deferred = true;
                                        return;
                                    }
                                } catch (ApplicationException e) {
                                    asyncMessage = handleActionException(e, respBuilder);
                                }
                                final Object finalMsg = asyncMessage;
                                completeAsyncOnEventLoop(ctx, pending, () ->
                                        writeFinalResponse(ctx, request, respBuilder, finalMsg, resolvedHost, keepAlive, true));
                                deferred = true;
                            } catch (Throwable t) {
                                logger.log(Level.SEVERE, "Unhandled error in async action: " + effectiveQuery, t);
                                completeAsyncOnEventLoop(ctx, pending, () -> {
                                    if (ctx.channel() == null || ctx.channel().isActive()) {
                                        respBuilder.setStatus(ResponseStatus.INTERNAL_SERVER_ERROR);
                                        writeFinalResponse(ctx, request, respBuilder, "Internal Server Error", resolvedHost, false, true);
                                    }
                                });
                                deferred = true;
                            } finally {
                                if (rawReq != null) {
                                    ReferenceCountUtil.safeRelease(rawReq);
                                }
                                Variables.clear();
                                if (!deferred) {
                                    resumeAfterInFlightLater(ctx);
                                }
                            }
                        });
                    } catch (RejectedExecutionException e) {
                        if (rawReq != null) {
                            ReferenceCountUtil.safeRelease(rawReq);
                        }
                        logger.log(Level.WARNING, "Async executor saturated, rejecting request: " + effectiveQuery, e);
                        response.setStatus(ResponseStatus.SERVICE_UNAVAILABLE);
                        writeFinalResponse(ctx, request, response, "Service Unavailable", host, false, false);
                        resumeAfterInFlight(ctx, pending);
                    }
                    return;
                }

                message = ApplicationManager.execute(action, effectiveQuery, context, effectiveMode);
                if (message instanceof CompletionStage<?>) {
                    CompletionStage<?> stage = (CompletionStage<?>) message;
                    // Fast-path already-completed CompletableFuture (e.g. cache hit or immediate error):
                    // write directly in this read without retaining rawReq, marking inFlight, or
                    // allocating a whenComplete lambda.
                    if (stage instanceof CompletableFuture<?>) {
                        CompletableFuture<?> cf = (CompletableFuture<?>) stage;
                        if (cf.isDone()) {
                            Object val = null;
                            Throwable err = null;
                            try {
                                val = cf.getNow(null);
                            } catch (Throwable t) {
                                err = t;
                            }
                            writeDeferred(ctx, request, response, val, err, host, keepAlive, effectiveQuery, false);
                            return;
                        }
                    }
                    PendingResponses pending = markInFlight(ctx);
                    handleDeferred(ctx, pending, rawReq, request, response, stage, host, keepAlive, effectiveQuery);
                    return;
                }
                if (message == null && query != null && query.length() > 1) {
                    message = "No response retrieved!";
                } else if (message instanceof Response) {
                    // Write the response; channelReadComplete flushes it.
                    ChannelFuture future = writeResponse(ctx, ((Response) message).get(), false);
                    // Close the connection after the write operation is done if necessary.
                    if (!keepAlive) {
                        future.addListener(ChannelFutureListener.CLOSE);
                    }
                    return;
                }
            }
        } catch (ApplicationException e) {
            message = handleActionException(e, response);
        }

        writeFinalResponse(ctx, request, response, message, host, keepAlive, false);
    }

    /**
     * Marshals an {@code @Action(isAsync = true)} response write and {@link #resumeAfterInFlight}
     * onto the channel's event loop in a single task submission (instead of separate write and
     * resume submissions), preserving HTTP/1.1 ordering with half the cross-thread wakeups.
     *
     * @param ctx         channel handler context
     * @param pending     per-channel in-flight tracking state
     * @param writeAction response-writing callback to execute on the event loop
     */
    private void completeAsyncOnEventLoop(ChannelHandlerContext ctx, PendingResponses pending, Runnable writeAction) {
        if (ctx.executor() == null || ctx.executor().inEventLoop()) {
            try {
                writeAction.run();
            } finally {
                resumeAfterInFlight(ctx, pending);
            }
            return;
        }
        try {
            ctx.executor().execute(() -> {
                try {
                    writeAction.run();
                } finally {
                    resumeAfterInFlight(ctx, pending);
                }
            });
        } catch (RejectedExecutionException e) {
            logger.log(Level.FINE, "Event loop rejected async completion task", e);
        }
    }

    /**
     * Completes a request whose action returned a {@link CompletionStage} without blocking the
     * Netty event loop or spawning a worker thread. When the stage completes on the channel's own
     * event loop (for example via {@link ResponseBuilder#executor()}), the response is written
     * directly in-thread with no cross-thread handoff.
     * <p>
     * Requests that arrive on the same connection meanwhile are answered after this one, in order.
     * There is no timeout, and the stage is not cancelled when the client disconnects: a stage
     * that never completes holds its request buffer, so actions should always complete the stage,
     * exceptionally if need be.
     */
    private void handleDeferred(ChannelHandlerContext ctx, PendingResponses pending, FullHttpRequest rawReq,
                                Request<FullHttpRequest, InputStream> request,
                                ResponseBuilder response, CompletionStage<?> stage, String host,
                                boolean keepAlive, String query) {
        // The request is released when channelRead0 (or the async task) returns, which is before
        // the stage completes. Keep it alive so body(), rawBody() and stream() stay valid until
        // the response is written.
        if (rawReq != null) {
            rawReq.retain();
        }
        stage.whenComplete((value, throwable) -> {
            if (ctx.executor() != null && !ctx.executor().inEventLoop()) {
                try {
                    ctx.executor().execute(() -> finishDeferred(ctx, pending, rawReq, request, response, value, throwable, host, keepAlive, query));
                } catch (RejectedExecutionException e) {
                    // Event loop shutting down; the connection is going away with it.
                    ReferenceCountUtil.safeRelease(rawReq);
                }
            } else {
                finishDeferred(ctx, pending, rawReq, request, response, value, throwable, host, keepAlive, query);
            }
        });
    }

    private void finishDeferred(ChannelHandlerContext ctx, PendingResponses pending, FullHttpRequest rawReq,
                                Request<FullHttpRequest, InputStream> request,
                                ResponseBuilder response, Object value, Throwable throwable,
                                String host, boolean keepAlive, String query) {
        try {
            writeDeferred(ctx, request, response, value, throwable, host, keepAlive, query, true);
        } finally {
            if (rawReq != null) {
                ReferenceCountUtil.safeRelease(rawReq);
            }
            resumeAfterInFlight(ctx, pending);
        }
    }

    private void writeDeferred(ChannelHandlerContext ctx, Request<FullHttpRequest, InputStream> request,
                               ResponseBuilder response, Object value, Throwable throwable,
                               String host, boolean keepAlive, String query, boolean flushImmediately) {
        if (ctx.channel() != null && !ctx.channel().isActive()) {
            return;
        }
        if (throwable != null) {
            Throwable cause = throwable;
            while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
                cause = cause.getCause();
            }
            if (cause instanceof ApplicationException) {
                Object errMessage = handleActionException((ApplicationException) cause, response);
                writeFinalResponse(ctx, request, response, errMessage, host, keepAlive, flushImmediately);
            } else {
                logger.log(Level.SEVERE, "Unhandled error in deferred action: " + query, cause);
                response.setStatus(ResponseStatus.INTERNAL_SERVER_ERROR);
                writeFinalResponse(ctx, request, response, "Internal Server Error", host, false, flushImmediately);
            }
            return;
        }
        if (value instanceof Response<?, ?>) {
            ChannelFuture future = writeResponse(ctx, ((Response<?, ?>) value).get(), flushImmediately);
            if (!keepAlive && future != null) {
                future.addListener(ChannelFutureListener.CLOSE);
            }
            return;
        }
        Object out = value != null ? value : "No response retrieved!";
        writeFinalResponse(ctx, request, response, out, host, keepAlive, flushImmediately);
    }

    private Object handleActionException(ApplicationException e, ResponseBuilder response) {
        ResponseStatus status = ResponseStatus.valueOf(e.getStatus());
        if (status == null) {
            status = ResponseStatus.INTERNAL_SERVER_ERROR;
        }
        if (status.code() >= 500) {
            logger.log(Level.SEVERE, e.getMessage(), e);
        }
        response.setStatus(status);
        return clientMessage(e, status.code());
    }

    /**
     * @param dispatched true when the action ran on the async executor; its response is flushed
     *                   at once. Otherwise the response is batched and flushed by
     *                   {@link #channelReadComplete}.
     */
    private void writeFinalResponse(ChannelHandlerContext ctx, Request<FullHttpRequest, InputStream> request,
                                    ResponseBuilder response, Object message, String host, boolean keepAlive,
                                    boolean dispatched) {
        if (ctx.channel() != null && !ctx.channel().isActive()) {
            return;
        }

        ByteBuf resp;
        ByteBufAllocator alloc = ctx.alloc();
        try {
            if (message instanceof ByteBuffer) {
                ByteBuffer buf = (ByteBuffer) message;
                resp = buf.hasRemaining() ? Unpooled.wrappedBuffer(buf) : Unpooled.EMPTY_BUFFER;
                buf.position(buf.limit());
            } else if (message instanceof byte[]) {
                byte[] bytes = (byte[]) message;
                resp = alloc != null ? alloc.ioBuffer(bytes.length).writeBytes(bytes) : copiedBuffer(bytes);
            } else {
                String text = String.valueOf(message);
                resp = alloc != null ? ByteBufUtil.writeUtf8(alloc, text) : copiedBuffer(text, CharsetUtil.UTF_8);
            }
        } catch (Exception e) {
            String errText = e.getMessage() != null ? e.getMessage() : "";
            resp = alloc != null ? ByteBufUtil.writeUtf8(alloc, errText) : copiedBuffer(errText, CharsetUtil.UTF_8);
        }

        /*
         * Wrap the body ByteBuf with the existing HttpHeaders and EmptyHttpHeaders.INSTANCE directly
         * instead of calling response.get().replace(resp), avoiding a second HttpHeaders allocation
         * and deep header copy on every response.
         */
        FullHttpResponse orig = response.get();
        HttpHeaders outHeaders = orig.headers();
        FullHttpResponse finalResponse = new DefaultFullHttpResponse(
                orig.protocolVersion(), orig.status(), resp, outHeaders, EmptyHttpHeaders.INSTANCE);
        // Send a session cookie only when the request has a session: one the client already holds,
        // or one an action created. The cookie counts only if it carries the id the server is
        // actually using; a client-supplied id that was rejected or regenerated is replaced.
        boolean hasSession = !(request instanceof RequestBuilder) || ((RequestBuilder) request).hasSession();
        String sessionId = hasSession ? request.getSession().getId() : null;
        boolean sessionCookieExists = !hasSession;
        if (hasSession) {
            for (Cookie cookie : request.cookies()) {
                if (cookie.name().equalsIgnoreCase(JSESSIONID) && sessionId.equals(cookie.value())) {
                    sessionCookieExists = true;
                    break;
                }
            }
        }

        if (!sessionCookieExists) {
            Cookie cookie = new CookieImpl(JSESSIONID);
            if (host.contains(":") && !host.startsWith("["))
                cookie.setDomain(host.substring(0, host.indexOf(":")));
            cookie.setValue(sessionId);
            cookie.setHttpOnly(true);
            cookie.setPath("/");
            cookie.setMaxAge(-1);

            outHeaders.add(HttpHeaderNames.SET_COOKIE, cookie.toString());
        }

        if (!outHeaders.contains(HttpHeaderNames.CONTENT_TYPE)) {
            outHeaders.set(HttpHeaderNames.CONTENT_TYPE,
                    (message instanceof byte[] || message instanceof ByteBuffer)
                            ? HttpHeaderValues.APPLICATION_OCTET_STREAM
                            : CONTENT_TYPE_HTML_UTF8);
        }

        switch (response.status()) {
            case TEMPORARY_REDIRECT:
            case MOVED_PERMANENTLY:
            case PERMANENT_REDIRECT:
                keepAlive = false;
                break;
            default:
                outHeaders.setInt(HttpHeaderNames.CONTENT_LENGTH, resp.readableBytes());
                break;
        }

        // Write the response; channelReadComplete flushes it together with any others from this read.
        ChannelFuture future = writeResponse(ctx, finalResponse, dispatched);
        // Close the connection after the write operation is done if necessary.
        if (!keepAlive && future != null) {
            future.addListener(ChannelFutureListener.CLOSE);
        }
    }

    private ResponseStatus authenticateRequest(Request<FullHttpRequest, InputStream> request, Context context) {
        Object authorization = (request instanceof RequestBuilder)
                ? ((RequestBuilder) request).header(HttpHeaderNames.AUTHORIZATION)
                : request.headers().get(Header.AUTHORIZATION);
        if (authorization != null) {
            String authHeader = authorization.toString();
            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                String token = authHeader.substring(7);

                JWTManager jwtManager = new JWTManager();
                jwtManager.withTokenGuard(new TokenGuard(this.configuration));
                String publicKey = configuration.get("jwt.key.public");
                String secret = configuration.get("jwt.secret");

                if (publicKey != null && !publicKey.trim().isEmpty()) {
                    jwtManager.withPublicKey(publicKey);
                } else if (secret != null && !secret.trim().isEmpty()) {
                    String secretFormat = configuration.get("jwt.secret.format");
                    if (secretFormat != null && secretFormat.equalsIgnoreCase("plain")) {
                        jwtManager.withSecret(secret);
                    } else {
                        jwtManager.withBase64Secret(secret);
                    }
                } else {
                    // Log a warning and reject the request to avoid using a weak/empty key.
                    logger.log(Level.WARNING, "Neither jwt.key.public nor jwt.secret is configured. " +
                            "Bearer token authentication is disabled. " +
                            "Please set jwt.secret (>= 256-bit) or jwt.key.public in application.properties.");
                    return ResponseStatus.UNAUTHORIZED;
                }

                String timezone = configuration.get("jwt.timezone");
                if (timezone != null && !timezone.trim().isEmpty()) {
                    try {
                        jwtManager.withTimezone(timezone);
                    } catch (NumberFormatException e) {
                        logger.log(Level.WARNING, "Invalid jwt.timezone value: " + timezone);
                    }
                }

                try {
                    Jws<Claims> claims = jwtManager.parseToken(token);
                    context.setAttribute("CLAIMS", claims);
                    return ResponseStatus.OK;
                } catch (JWTManager.BlockedTokenException e) {
                    logger.log(Level.WARNING, "Token blocked: " + e.getMessage());
                    return ResponseStatus.FORBIDDEN;
                } catch (MalformedJwtException | IllegalArgumentException e) {
                    logger.log(Level.WARNING, "JWT validation failed: " + e.getMessage());
                    return ResponseStatus.BAD_REQUEST;
                } catch (JwtException e) {
                    // Log authentication failure
                    logger.log(Level.WARNING, "JWT validation failed: " + e.getMessage());
                    return ResponseStatus.UNAUTHORIZED;
                }
            }
        }
        return ResponseStatus.OK; // Allow requests without a token
    }

    private boolean isSSE(Request<FullHttpRequest, InputStream> request) {
        Object acceptHeader = (request instanceof RequestBuilder)
                ? ((RequestBuilder) request).header(HttpHeaderNames.ACCEPT)
                : request.headers().get(Header.ACCEPT);
        return acceptHeader != null && acceptHeader.toString().contains("text/event-stream");
    }



    private void handleSSE(final ChannelHandlerContext ctx, final Request<FullHttpRequest, InputStream> request,
                           Response<FullHttpResponse, FullHttpResponse> response, final Context context) {
        String query = request.query();

        // Guard against null/empty query before any processing
        if (query == null || query.trim().isEmpty()) {
            ByteBuf respBuf = copiedBuffer("Bad Request: missing query.", CharsetUtil.UTF_8);
            FullHttpResponse errResponse = new DefaultFullHttpResponse(HTTP_1_1, HttpResponseStatus.BAD_REQUEST, respBuf);
            errResponse.headers().set(HttpHeaderNames.CONTENT_TYPE, CONTENT_TYPE_TEXT_UTF8);
            errResponse.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, respBuf.readableBytes());
            ctx.writeAndFlush(errResponse).addListener(ChannelFutureListener.CLOSE);
            return;
        }

        try {
            // 1. Execute the action first — mirrors HttpServer.handleSSE ordering
            Mode mode = Mode.fromName(request.method().name());
            Object call = ApplicationManager.call(query, context, mode);

            String sessionId = context.getId();
            Object pmAttr = context.getAttribute("sse.push.manager");
            SSEPushManager pushManager = (pmAttr instanceof SSEPushManager)
                    ? (SSEPushManager) pmAttr
                    : SSEPushManager.getInstance();

            // 2. Attempt to register this channel as the persistent SSE stream for this session.
            //    register() returns non-null only on the FIRST call for a given sessionId.
            Object registration = pushManager.register(sessionId, response);

            final boolean isNew = (registration != null);
            if (isNew) {
                // First connection for this session: set SSE headers and keep the channel open.
                response.addHeader(Header.CONTENT_TYPE.name(), "text/event-stream; charset=utf-8");
                response.addHeader(Header.CACHE_CONTROL.name(), "no-cache");
                response.addHeader(Header.CONNECTION.name(), "keep-alive");
                response.addHeader(Header.TRANSFER_ENCODING.name(), "chunked");
                response.addHeader("X-Accel-Buffering", "no");

                // Write headers-only response to establish the chunked stream, then push
                // the first event only after the headers have been flushed to the client.
                // This prevents the DefaultHttpContent chunk from racing ahead of the headers.
                HttpResponse initialResponse = new DefaultHttpResponse(HTTP_1_1, OK);
                initialResponse.headers().setAll(response.get().headers());

                ctx.writeAndFlush(initialResponse).addListener((ChannelFutureListener) future -> {
                    if (future.isSuccess()) {
                        pushToManager(pushManager, sessionId, call);
                    } else {
                        logger.log(Level.WARNING, "SSE header flush failed for session: " + sessionId, future.cause());
                        pushManager.remove(sessionId);
                    }
                });
            } else {
                // registration == null: a persistent stream already exists for this session.
                // Push the result through the registered persistent channel immediately —
                // in Netty mode SSEPushManager.push() writes a DefaultHttpContent directly
                // to the persistent channel's ctx. Nothing is written on this connection.
                pushToManager(pushManager, sessionId, call);

                // 5. Return the result as a normal JSON response for this specific request and close it
                ByteBuf respBuf = copiedBuffer(String.valueOf(call), CharsetUtil.UTF_8);
                FullHttpResponse fullResponse = response.get().replace(respBuf);
                fullResponse.headers().set(HttpHeaderNames.CONTENT_TYPE, CONTENT_TYPE_JSON_UTF8);
                fullResponse.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, respBuf.readableBytes());

                // Ensure this specific request's connection is closed after flushing
                ctx.writeAndFlush(fullResponse).addListener(ChannelFutureListener.CLOSE);
            }
        } catch (ApplicationException e) {
            ByteBuf respBuf = copiedBuffer(clientMessage(e, 500), CharsetUtil.UTF_8);
            FullHttpResponse fullResponse = new DefaultFullHttpResponse(HTTP_1_1,
                    HttpResponseStatus.INTERNAL_SERVER_ERROR, respBuf);
            fullResponse.headers().set(HttpHeaderNames.CONTENT_TYPE, CONTENT_TYPE_JSON_UTF8);
            fullResponse.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, respBuf.readableBytes());
            ctx.writeAndFlush(fullResponse).addListener(ChannelFutureListener.CLOSE);
            logger.log(Level.WARNING, "SSE Application Exception: " + e.getMessage(), e);
        }
    }

    private void pushToManager(SSEPushManager pushManager, String sessionId, Object call) {
        if (call instanceof Builder) {
            pushManager.push(sessionId, (Builder) call);
        } else if (call instanceof String) {
            Builder builder = new Builder();
            try {
                builder.parse((String) call);
                pushManager.push(sessionId, builder);
            } catch (ApplicationException ignore) {
                // If not a JSON builder, push as raw text if supported or ignore
            }
        } else if (call != null) {
            logger.log(Level.WARNING, "pushToManager: unhandled call result type ''{0}'' for session ''{1}'' — result discarded.",
                    new Object[]{call.getClass().getName(), sessionId});
        }
    }

    private void sendErrorResponse(ChannelHandlerContext ctx, FullHttpResponse response, String message,
                                   CharSequence allowOrigin) {
        ByteBuf content = copiedBuffer(message, CharsetUtil.UTF_8);
        FullHttpResponse fullResponse = new DefaultFullHttpResponse(
                response.protocolVersion(), response.status(), content, response.headers(), EmptyHttpHeaders.INSTANCE);
        fullResponse.headers().set(HttpHeaderNames.CONTENT_TYPE, CONTENT_TYPE_TEXT_UTF8);
        fullResponse.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
        // CORS header must be present even on error responses so the browser
        // can read the status code and body instead of reporting a CORS failure.
        if (allowOrigin != null && allowOrigin.length() > 0) {
            fullResponse.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, allowOrigin);
        }
        ctx.writeAndFlush(fullResponse).addListener(ChannelFutureListener.CLOSE);
    }

    /**
     * Maps a Netty {@link HttpMethod} singleton to tinystruct's {@link Mode} using reference
     * equality for standard HTTP verbs, avoiding string-based enum lookups on the hot path.
     *
     * @param m Netty HTTP method
     * @return corresponding tinystruct {@link Mode}
     */
    private static Mode modeFromHttpMethod(HttpMethod m) {
        if (m == HttpMethod.GET) return Mode.HTTP_GET;
        if (m == HttpMethod.POST) return Mode.HTTP_POST;
        if (m == HttpMethod.PUT) return Mode.HTTP_PUT;
        if (m == HttpMethod.DELETE) return Mode.HTTP_DELETE;
        if (m == HttpMethod.PATCH) return Mode.HTTP_PATCH;
        if (m == HttpMethod.HEAD) return Mode.HTTP_HEAD;
        if (m == HttpMethod.OPTIONS) return Mode.HTTP_OPTIONS;
        return Mode.fromName(m.name());
    }

    /**
     * Text sent to the client for an error. 4xx messages describe the client's mistake and are
     * kept. 5xx messages can carry internal details (SQL, class names), so outside
     * {@code system.environment=development} they are replaced with a generic text; the full
     * error is still logged.
     */
    private String clientMessage(ApplicationException e, int status) {
        String environment = configuration.getOrDefault("system.environment", "production");
        if (status >= 500 && !"development".equalsIgnoreCase(environment)) {
            return "Internal Server Error";
        }
        return e.getMessage() != null ? e.getMessage() : "Error in request processing";
    }

    static boolean isValidHost(String host) {
        if (host == null) {
            return false;
        }
        int len = host.length();
        if (len == 0) {
            return false;
        }
        int pos;
        if (host.charAt(0) == '[') {
            int close = host.indexOf(']', 1);
            if (close <= 1) {
                return false;
            }
            for (int i = 1; i < close; i++) {
                char c = host.charAt(i);
                boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
                if (!hex && c != ':' && c != '.') {
                    return false;
                }
            }
            pos = close + 1;
        } else {
            pos = 0;
            while (pos < len) {
                char c = host.charAt(pos);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9') || c == '.' || c == '-';
                if (!ok) {
                    break;
                }
                pos++;
            }
            if (pos == 0) {
                return false;
            }
        }
        if (pos == len) {
            return true;
        }
        if (host.charAt(pos) != ':') {
            return false;
        }
        int digits = len - (pos + 1);
        if (digits < 1 || digits > 5) {
            return false;
        }
        for (int i = pos + 1; i < len; i++) {
            char c = host.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /**
     * Writes a response. A synchronous action answers inside channelRead, so the write is only
     * queued and {@link #channelReadComplete} flushes once per read: responses to pipelined
     * requests that arrived together leave in one syscall. An action dispatched to the async
     * executor ({@code @Action(isAsync = true)}) finishes after that read, when no read-complete
     * event is coming, so its response is flushed at once.
     */
    private static ChannelFuture writeResponse(ChannelHandlerContext ctx, Object msg, boolean dispatched) {
        return dispatched ? ctx.writeAndFlush(msg) : ctx.write(msg);
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        ctx.flush();
    }

}
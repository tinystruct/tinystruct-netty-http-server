package org.tinystruct.handler;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.tinystruct.AbstractApplication;
import org.tinystruct.ApplicationException;
import org.tinystruct.http.Header;
import org.tinystruct.http.Request;
import org.tinystruct.http.RequestBuilder;
import org.tinystruct.http.Response;
import org.tinystruct.http.ResponseBuilder;
import org.tinystruct.system.ApplicationManager;
import org.tinystruct.system.Configuration;
import org.tinystruct.system.Settings;
import org.tinystruct.system.annotation.Action;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class DeferredActionTest {

    public static class TestApp extends AbstractApplication {
        @Override
        public void init() {
            this.setTemplateRequired(false);
        }

        @Override
        public String version() {
            return "1.0.0";
        }

        @Action("deferred-delay")
        public Object deferredDelay(int ms, Response<?, ?> response) {
            response.addHeader(Header.CONTENT_TYPE.name(), "text/plain; charset=UTF-8");
            String body = Integer.toString(ms);
            if (ms <= 0) {
                return body;
            }
            ResponseBuilder rb = (ResponseBuilder) response;
            CompletableFuture<String> future = new CompletableFuture<>();
            rb.executor().schedule(() -> future.complete(body), ms, TimeUnit.MILLISECONDS);
            return future;
        }

        @Action("deferred-error")
        public CompletableFuture<String> deferredError() {
            CompletableFuture<String> future = new CompletableFuture<>();
            future.completeExceptionally(new ApplicationException("not found", 404));
            return future;
        }

        @Action("raw-echo")
        public byte[] rawEcho(Request<?, ?> request, Response<?, ?> response) {
            response.addHeader(Header.CONTENT_TYPE.name(), "application/octet-stream");
            return ((RequestBuilder) request).rawBody();
        }

        @Action("stream-echo")
        public byte[] streamEcho(Request<?, ?> request, Response<?, ?> response) throws IOException {
            response.addHeader(Header.CONTENT_TYPE.name(), "application/octet-stream");
            try (InputStream in = (InputStream) request.stream()) {
                return in.readAllBytes();
            }
        }

        @Action("context-id")
        public String contextId() {
            return String.valueOf(getContext().getId());
        }

        /** Reads the body only when the timer fires, after channelRead0 has returned. */
        @Action("deferred-echo")
        public CompletableFuture<byte[]> deferredEcho(Request<?, ?> request, Response<?, ?> response) {
            response.addHeader(Header.CONTENT_TYPE.name(), "application/octet-stream");
            CompletableFuture<byte[]> future = new CompletableFuture<>();
            ((ResponseBuilder) response).executor().schedule(
                    () -> future.complete(((RequestBuilder) request).rawBody()), 10, TimeUnit.MILLISECONDS);
            return future;
        }

        // Static: the action runs on a per-session clone of the app, not on the installed instance.
        static volatile CompletableFuture<String> lastPending;

        @Action("deferred-pending")
        public CompletableFuture<String> deferredPending() {
            CompletableFuture<String> f = new CompletableFuture<>();
            lastPending = f;
            return f;
        }

        /** Sets a header straight from a request value, which ResponseHeaders would have cleaned. */
        @Action("echo-header")
        public String echoHeader(Request<?, ?> request, Response<?, ?> response) {
            response.addHeader("X-Echo", request.getParameter("v"));
            return "ok";
        }

        @Action("route-a")
        public String routeA() {
            return "a";
        }

        @Action("route-b")
        public String routeB() {
            return "b";
        }

        @Action("deferred-completed")
        public CompletableFuture<String> deferredCompleted() {
            return CompletableFuture.completedFuture("instant");
        }

        @Action("deferred-runtime-error")
        public CompletableFuture<String> deferredRuntimeError() {
            CompletableFuture<String> f = new CompletableFuture<>();
            f.completeExceptionally(new IllegalStateException("boom"));
            return f;
        }

        @Action("sum-query")
        public String sumQuery(Request<?, ?> request, Response<?, ?> response) {
            response.addHeader(Header.CONTENT_TYPE.name(), "text/plain; charset=UTF-8");
            long sum = 0;
            for (String name : request.parameterNames()) {
                String v = request.getParameter(name);
                if (v != null && !v.isEmpty()) {
                    sum += Long.parseLong(v);
                }
            }
            return Long.toString(sum);
        }
    }

    private static FullHttpRequest get(String uri) {
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
        req.headers().set(HttpHeaderNames.HOST, "localhost");
        return req;
    }

    private static FullHttpRequest post(String uri, byte[] payload) {
        FullHttpRequest req = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.POST, uri, Unpooled.wrappedBuffer(payload));
        req.headers().set(HttpHeaderNames.HOST, "localhost");
        req.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/octet-stream");
        req.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, payload.length);
        return req;
    }

    private static byte[] bytes(FullHttpResponse resp) {
        byte[] got = new byte[resp.content().readableBytes()];
        resp.content().getBytes(resp.content().readerIndex(), got);
        return got;
    }

    private static Configuration<String> config;
    private static TestApp testApp;

    @BeforeAll
    static void setup() throws ApplicationException {
        config = new Settings();
        config.set("default.url_rewrite", "enabled");
        config.set("system.environment", "production");
        ApplicationManager.init(config);
        testApp = new TestApp();
        ApplicationManager.install(testApp);
    }

    @Test
    void deferredDelayCompletesOnEventLoopTimer() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        channel.freezeTime(); // timers fire only when the test advances the clock
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/deferred-delay/25");
        req.headers().set(HttpHeaderNames.HOST, "localhost");

        assertFalse(channel.writeInbound(req));
        assertNull(channel.readOutbound(), "Response should not be written before the timer fires");

        channel.advanceTimeBy(25, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();

        FullHttpResponse resp = channel.readOutbound();
        assertNotNull(resp, "Response should be written once the EventLoop timer fires");
        try {
            assertEquals(HttpResponseStatus.OK, resp.status());
            assertEquals("25", resp.content().toString(CharsetUtil.UTF_8));
            assertEquals("2", resp.headers().get(HttpHeaderNames.CONTENT_LENGTH));
        } finally {
            resp.release();
        }
        channel.finishAndReleaseAll();
    }

    @Test
    void deferredZeroDelayCompletesSynchronously() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/deferred-delay/0");
        req.headers().set(HttpHeaderNames.HOST, "localhost");

        channel.writeInbound(req);
        FullHttpResponse resp = channel.readOutbound();
        assertNotNull(resp);
        try {
            assertEquals(HttpResponseStatus.OK, resp.status());
            assertEquals("0", resp.content().toString(CharsetUtil.UTF_8));
        } finally {
            resp.release();
        }
        channel.finishAndReleaseAll();
    }

    @Test
    void deferredApplicationExceptionMapsStatus() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/deferred-error");
        req.headers().set(HttpHeaderNames.HOST, "localhost");

        channel.writeInbound(req);
        FullHttpResponse resp = channel.readOutbound();
        assertNotNull(resp);
        try {
            assertEquals(HttpResponseStatus.NOT_FOUND, resp.status());
            assertEquals("not found", resp.content().toString(CharsetUtil.UTF_8));
        } finally {
            resp.release();
        }
        channel.finishAndReleaseAll();
    }

    @Test
    void rawBodyPreservesArbitraryBinaryBytes() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        byte[] payload = new byte[]{(byte) 0xFF, 0x00, '%', 'Z', 'Z', (byte) 0x80, 0x42, (byte) 0xFE};
        FullHttpRequest req = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.POST, "/raw-echo", Unpooled.wrappedBuffer(payload));
        req.headers().set(HttpHeaderNames.HOST, "localhost");
        req.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/octet-stream");
        req.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, payload.length);

        channel.writeInbound(req);
        FullHttpResponse resp = channel.readOutbound();
        assertNotNull(resp);
        try {
            assertEquals(HttpResponseStatus.OK, resp.status());
            byte[] got = new byte[resp.content().readableBytes()];
            resp.content().readBytes(got);
            assertTrue(Arrays.equals(payload, got));
        } finally {
            resp.release();
        }
        channel.finishAndReleaseAll();
    }

    @Test
    void pipelinedRequestWaitsForEarlierDeferredResponse() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        channel.freezeTime(); // timers fire only when the test advances the clock
        // Both requests arrive in one read, the first deferred and the second immediate.
        channel.writeInbound(get("/deferred-delay/25"), get("/deferred-delay/0"));
        assertNull(channel.readOutbound(), "the second response must not overtake the first");
        assertFalse(channel.config().isAutoRead(), "reading pauses while a request is queued");

        channel.advanceTimeBy(25, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();

        FullHttpResponse first = channel.readOutbound();
        FullHttpResponse second = channel.readOutbound();
        assertNotNull(first);
        assertNotNull(second, "the queued request is answered once the deferred one is written");
        try {
            assertEquals("25", first.content().toString(CharsetUtil.UTF_8));
            assertEquals("0", second.content().toString(CharsetUtil.UTF_8));
        } finally {
            first.release();
            second.release();
        }
        assertTrue(channel.config().isAutoRead(), "reading resumes once the backlog is drained");
        channel.finishAndReleaseAll();
    }

    @Test
    void deferredActionCanReadBodyAfterChannelReadReturns() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        channel.freezeTime(); // timers fire only when the test advances the clock
        byte[] payload = new byte[]{1, 2, 3, (byte) 0xFF, 0, 42};
        FullHttpRequest req = post("/deferred-echo", payload);
        channel.writeInbound(req);
        assertNull(channel.readOutbound(), "no response before the timer fires");
        assertEquals(1, req.refCnt(), "the request stays retained until the deferred response is written");

        channel.advanceTimeBy(10, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();

        FullHttpResponse resp = channel.readOutbound();
        assertNotNull(resp);
        try {
            assertEquals(HttpResponseStatus.OK, resp.status());
            assertArrayEquals(payload, bytes(resp));
        } finally {
            resp.release();
        }
        assertEquals(0, req.refCnt(), "the request is released after the response");
        channel.finishAndReleaseAll();
    }

    @Test
    void streamReturnsTheBodyWithoutConsumingIt() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        byte[] payload = new byte[]{(byte) 0x80, 0x00, 'a', (byte) 0xFE};
        channel.writeInbound(post("/stream-echo", payload));
        FullHttpResponse resp = channel.readOutbound();
        assertNotNull(resp);
        try {
            assertArrayEquals(payload, bytes(resp));
        } finally {
            resp.release();
        }
        channel.finishAndReleaseAll();
    }

    @Test
    void sessionlessRequestsGetTheirOwnContextIdAndNoCookie() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        channel.writeInbound(get("/context-id"));
        channel.writeInbound(get("/context-id"));
        FullHttpResponse first = channel.readOutbound();
        FullHttpResponse second = channel.readOutbound();
        assertNotNull(first);
        assertNotNull(second);
        try {
            String a = first.content().toString(CharsetUtil.UTF_8);
            String b = second.content().toString(CharsetUtil.UTF_8);
            // The id keys the application clone, so sessionless requests must not share one.
            assertNotEquals("null", a);
            assertNotEquals(a, b);
            assertNull(first.headers().get(HttpHeaderNames.SET_COOKIE), "no session, so no cookie");
        } finally {
            first.release();
            second.release();
        }
        channel.finishAndReleaseAll();
    }

    /**
     * Verifies the fast path for an already-completed CompletableFuture: the response is written
     * synchronously without retaining the request buffer or marking the channel in-flight.
     */
    @Test
    void completedFutureFastPathWritesImmediately() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        FullHttpRequest req = get("/deferred-completed");
        channel.writeInbound(req);

        FullHttpResponse resp = channel.readOutbound();
        assertNotNull(resp, "already-completed future should write synchronously");
        try {
            assertEquals(HttpResponseStatus.OK, resp.status());
            assertEquals("instant", resp.content().toString(CharsetUtil.UTF_8));
        } finally {
            resp.release();
        }
        assertEquals(0, req.refCnt(), "request buffer should be released");
        channel.finishAndReleaseAll();
    }

    /**
     * Closing the channel while a deferred stage is pending releases the queued pipelined requests
     * at once, leaves the application's stage alone (it may be shared with other requests), and
     * releases the in-flight request when the stage completes.
     */
    @Test
    void channelInactiveReleasesQueuedRequestsWithoutCancellingTheStage() {
        TestApp.lastPending = null;
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        FullHttpRequest first = get("/deferred-pending");
        FullHttpRequest second = get("/deferred-completed");
        channel.writeInbound(first, second);

        CompletableFuture<String> pending = TestApp.lastPending;
        assertNotNull(pending);
        assertFalse(pending.isDone());
        assertEquals(1, first.refCnt(), "in-flight request is retained");
        assertEquals(1, second.refCnt(), "queued pipelined request is retained");

        channel.close();

        assertFalse(pending.isDone(), "the application's stage must not be cancelled");
        assertEquals(0, second.refCnt(), "queued pipelined request must be released on channelInactive");
        assertEquals(1, first.refCnt(), "in-flight request stays valid while the stage may still read it");

        assertTrue(pending.complete("late"));
        assertEquals(0, first.refCnt(), "in-flight request must be released when the stage completes");
        assertNull(channel.readOutbound(), "nothing is written to a closed channel");
        channel.finishAndReleaseAll();
    }

    /** A CR/LF in a header value set by an action is rejected instead of injecting a header. */
    @Test
    void headerValueWithCrLfIsRejected() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        channel.writeInbound(get("/echo-header?v=x%0d%0aSet-Cookie:%20evil=1"));

        FullHttpResponse resp = channel.readOutbound();
        assertNotNull(resp);
        try {
            assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, resp.status());
            assertNull(resp.headers().get("X-Echo"));
            for (String cookie : resp.headers().getAll(HttpHeaderNames.SET_COOKIE)) {
                assertFalse(cookie.contains("evil"), "injected header: " + cookie);
            }
        } finally {
            resp.release();
        }
        channel.finishAndReleaseAll();
    }

    /** The route comes from the URI's q, never from a form field of the same name. */
    @Test
    void formFieldCannotOverrideTheRoute() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        byte[] form = "q=route-b".getBytes(CharsetUtil.UTF_8);
        FullHttpRequest req = post("/?q=route-a", form);
        req.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/x-www-form-urlencoded");
        channel.writeInbound(req);

        FullHttpResponse resp = channel.readOutbound();
        assertNotNull(resp);
        try {
            assertEquals("a", resp.content().toString(CharsetUtil.UTF_8));
        } finally {
            resp.release();
        }
        channel.finishAndReleaseAll();
    }

    /**
     * The fast query parser gives the same parameters as Netty's QueryStringDecoder for URIs with
     * nothing to decode, and URI values replace form values of the same name on both paths.
     */
    @Test
    void fastQueryParserMatchesQueryStringDecoder() {
        String[] uris = {
                "/p?a=1&b=2", "/p?a=1;b=2", "/p?a=1&a=2", "/p?=x&y", "/p?a=b=c", "/p?&&a=1&",
                "/p?a#frag", "/p#x?a=1", "/p?", "/p?flag&empty=", "/?q=user/42&lang=en"
        };
        for (String uri : uris) {
            RequestBuilder request = new RequestBuilder(get(uri));
            java.util.Map<String, java.util.List<String>> expected =
                    new io.netty.handler.codec.http.QueryStringDecoder(uri).parameters();
            assertEquals(new java.util.TreeSet<>(expected.keySet()),
                    new java.util.TreeSet<>(Arrays.asList(request.parameterNames())), "names for " + uri);
            for (java.util.Map.Entry<String, java.util.List<String>> e : expected.entrySet()) {
                assertEquals(e.getValue().get(0), request.getParameter(e.getKey()), e.getKey() + " in " + uri);
            }
        }

        // URI values replace form values of the same name, on the fast and the decoder path alike.
        for (String uri : new String[]{"/p?name=uri", "/p?name=ur%69"}) {
            FullHttpRequest req = post(uri, "name=form&other=1".getBytes(CharsetUtil.UTF_8));
            req.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/x-www-form-urlencoded");
            RequestBuilder request = new RequestBuilder(req);
            assertEquals("uri", request.getParameter("name"), uri);
            assertEquals("1", request.getParameter("other"), uri);
            req.release();
        }
    }

    /**
     * Verifies that a deferred CompletableFuture completing with a non-ApplicationException
     * produces a 500 Internal Server Error response and closes the connection.
     */
    @Test
    void deferredRuntimeExceptionReturns500AndClosesConnection() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        channel.writeInbound(get("/deferred-runtime-error"));

        FullHttpResponse resp = channel.readOutbound();
        assertNotNull(resp);
        try {
            assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, resp.status());
            assertEquals("Internal Server Error", resp.content().toString(CharsetUtil.UTF_8));
        } finally {
            resp.release();
        }
        assertFalse(channel.isOpen(), "connection should close after unhandled 500");
        channel.finishAndReleaseAll();
    }

    /**
     * Verifies RequestBuilder's fast-path simple query parser handles multiple parameters,
     * empty values, and valueless flags accurately.
     */
    @Test
    void queryParametersFastPathParsesSimpleAndEmptyValues() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(config));
        channel.writeInbound(get("/sum-query?a=13&b=42&empty=&flag"));
        FullHttpResponse resp = channel.readOutbound();
        assertNotNull(resp);
        try {
            assertEquals(HttpResponseStatus.OK, resp.status());
            assertEquals("55", resp.content().toString(CharsetUtil.UTF_8));
        } finally {
            resp.release();
        }
        channel.finishAndReleaseAll();
    }

    /**
     * Verifies that concurrent requests to a stateless (templateRequired == false) application
     * sharing one HttpRequestHandler maintain strict per-request parameter and response isolation.
     */
    @Test
    void concurrentStatelessRequestsMaintainIsolation() throws Exception {
        int threads = 8;
        int perThread = 200;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
        HttpRequestHandler sharedHandler = new HttpRequestHandler(config);
        try {
            for (int t = 0; t < threads; t++) {
                final int base = (t + 1) * 100;
                futures.add(pool.submit(() -> {
                    EmbeddedChannel ch = new EmbeddedChannel(sharedHandler);
                    try {
                        for (int i = 0; i < perThread; i++) {
                            int a = base + i;
                            int b = i;
                            ch.writeInbound(get("/sum-query?a=" + a + "&b=" + b));
                            FullHttpResponse resp = ch.readOutbound();
                            assertNotNull(resp);
                            try {
                                assertEquals(String.valueOf(a + b), resp.content().toString(CharsetUtil.UTF_8));
                            } finally {
                                resp.release();
                            }
                        }
                    } finally {
                        ch.finishAndReleaseAll();
                    }
                }));
            }
            for (java.util.concurrent.Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}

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

    @BeforeAll
    static void setup() throws ApplicationException {
        config = new Settings();
        config.set("default.url_rewrite", "enabled");
        config.set("system.environment", "production");
        ApplicationManager.init(config);
        ApplicationManager.install(new TestApp());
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
}

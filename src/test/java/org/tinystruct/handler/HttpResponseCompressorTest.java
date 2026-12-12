package org.tinystruct.handler;

import com.aayushatharva.brotli4j.decoder.Decoder;
import com.aayushatharva.brotli4j.decoder.DecoderJNI;
import com.aayushatharva.brotli4j.decoder.DirectDecompress;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.tinystruct.AbstractApplication;
import org.tinystruct.ApplicationException;
import org.tinystruct.http.Header;
import org.tinystruct.http.Response;
import org.tinystruct.system.ApplicationManager;
import org.tinystruct.system.Configuration;
import org.tinystruct.system.Settings;
import org.tinystruct.system.annotation.Action;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class HttpResponseCompressorTest {
    private static final String LARGE = "{\"items\":[" + "{\"id\":1,\"name\":\"Alpha Widget\"},".repeat(100) + "{}]}";

    public static class CompressionApp extends AbstractApplication {
        @Override
        public void init() {
            this.setTemplateRequired(false);
        }

        @Override
        public String version() {
            return "1.0.0";
        }

        @Action("compress-large")
        public String large(Response<?, ?> response) {
            response.addHeader(Header.CONTENT_TYPE.name(), "application/json; charset=UTF-8");
            return LARGE;
        }

        @Action("compress-binary")
        public byte[] binary(Response<?, ?> response) {
            response.addHeader(Header.CONTENT_TYPE.name(), "application/octet-stream");
            return LARGE.getBytes(StandardCharsets.UTF_8);
        }

        @Action("compress-small")
        public String small() {
            return "ok";
        }
    }

    private static Configuration<String> config;

    @BeforeAll
    static void setup() throws ApplicationException {
        config = new Settings();
        config.set("default.url_rewrite", "enabled");
        config.set("system.environment", "production");
        ApplicationManager.init(config);
        ApplicationManager.install(new CompressionApp());
    }

    private static EmbeddedChannel channel() {
        // Same order as NettyHttpServer: compressor before the aggregator, request handler last.
        return new EmbeddedChannel(new HttpResponseCompressor(6, 1024),
                new HttpObjectAggregator(1 << 20), new HttpRequestHandler(config));
    }

    private static FullHttpRequest get(String uri, String acceptEncoding) {
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
        req.headers().set(HttpHeaderNames.HOST, "localhost");
        if (acceptEncoding != null) {
            req.headers().set(HttpHeaderNames.ACCEPT_ENCODING, acceptEncoding);
        }
        return req;
    }

    /** Collects one response from the outbound side: its head plus its body bytes. */
    private static Object[] readResponse(EmbeddedChannel channel) {
        HttpResponse head = null;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        Object msg;
        while ((msg = channel.readOutbound()) != null) {
            try {
                if (msg instanceof HttpResponse) {
                    head = (HttpResponse) msg;
                }
                if (msg instanceof HttpContent) {
                    ByteBuf content = ((HttpContent) msg).content();
                    byte[] bytes = new byte[content.readableBytes()];
                    content.getBytes(content.readerIndex(), bytes);
                    body.writeBytes(bytes);
                    if (msg instanceof LastHttpContent) {
                        break;
                    }
                }
            } finally {
                ReferenceCountUtil.release(msg);
            }
        }
        assertNotNull(head, "no response written");
        return new Object[]{head, body.toByteArray()};
    }

    private static String gunzip(byte[] bytes) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void compressesActionResponseWhenGzipIsAccepted() throws IOException {
        EmbeddedChannel channel = channel();
        channel.writeInbound(get("/compress-large", "gzip, br"));
        Object[] r = readResponse(channel);
        HttpResponse head = (HttpResponse) r[0];
        byte[] body = (byte[]) r[1];

        assertEquals(HttpResponseStatus.OK, head.status());
        assertEquals("gzip", head.headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertTrue(head.headers().containsValue(HttpHeaderNames.VARY, "Accept-Encoding", true));
        assertTrue(head.headers().get(HttpHeaderNames.CONTENT_TYPE).startsWith("application/json"));
        assertEquals(String.valueOf(body.length), head.headers().get(HttpHeaderNames.CONTENT_LENGTH),
                "a keep-alive response must keep an exact Content-Length");
        assertTrue(body.length < LARGE.length());
        assertEquals(LARGE, gunzip(body));
        channel.finishAndReleaseAll();
    }

    @Test
    void leavesResponseUncompressedWithoutAcceptEncoding() {
        EmbeddedChannel channel = channel();
        channel.writeInbound(get("/compress-large", null));
        Object[] r = readResponse(channel);
        HttpResponse head = (HttpResponse) r[0];

        assertNull(head.headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertTrue(head.headers().containsValue(HttpHeaderNames.VARY, "Accept-Encoding", true));
        assertEquals(LARGE, new String((byte[]) r[1], StandardCharsets.UTF_8));
        channel.finishAndReleaseAll();
    }

    @Test
    void honoursZeroQualityForGzip() {
        EmbeddedChannel channel = channel();
        channel.writeInbound(get("/compress-large", "gzip;q=0"));
        Object[] r = readResponse(channel);

        assertNull(((HttpResponse) r[0]).headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertEquals(LARGE, new String((byte[]) r[1], StandardCharsets.UTF_8));
        channel.finishAndReleaseAll();
    }

    @Test
    void skipsBodiesBelowMinLength() {
        EmbeddedChannel channel = channel();
        channel.writeInbound(get("/compress-small", "gzip"));
        Object[] r = readResponse(channel);

        assertNull(((HttpResponse) r[0]).headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertEquals("ok", new String((byte[]) r[1], StandardCharsets.UTF_8));
        channel.finishAndReleaseAll();
    }

    @Test
    void leavesBinaryContentTypesUncompressed() {
        EmbeddedChannel channel = channel();
        channel.writeInbound(get("/compress-binary", "gzip"));
        Object[] r = readResponse(channel);

        assertNull(((HttpResponse) r[0]).headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertEquals(LARGE, new String((byte[]) r[1], StandardCharsets.UTF_8));
        channel.finishAndReleaseAll();
    }

    @Test
    void classifiesContentTypes() {
        assertTrue(HttpResponseCompressor.isCompressible("application/json; charset=UTF-8"));
        assertTrue(HttpResponseCompressor.isCompressible("TEXT/HTML"));
        assertTrue(HttpResponseCompressor.isCompressible("application/problem+json"));
        assertFalse(HttpResponseCompressor.isCompressible("text/event-stream; charset=utf-8"));
        assertFalse(HttpResponseCompressor.isCompressible("application/octet-stream"));
        assertFalse(HttpResponseCompressor.isCompressible("image/png"));
        assertFalse(HttpResponseCompressor.isCompressible(null));
    }

    @Test
    void keepsPipelinedResponsesPairedWithTheirRequests() throws IOException {
        EmbeddedChannel channel = channel();
        channel.writeInbound(get("/compress-large", null));
        channel.writeInbound(get("/compress-large", "gzip"));

        Object[] first = readResponse(channel);
        Object[] second = readResponse(channel);
        assertNull(((HttpResponse) first[0]).headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertEquals("gzip", ((HttpResponse) second[0]).headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertEquals(LARGE, gunzip((byte[]) second[1]));
        channel.finishAndReleaseAll();
    }

    @Test
    void passesThroughAlreadyEncodedAndStreamedResponses() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpResponseCompressor(6, 0));
        byte[] payload = LARGE.getBytes(StandardCharsets.UTF_8);

        // An action that set its own Content-Encoding keeps its bytes as they are.
        channel.writeInbound(get("/", "gzip"));
        DefaultFullHttpResponse encoded = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                Unpooled.wrappedBuffer(payload));
        encoded.headers().set(HttpHeaderNames.CONTENT_ENCODING, "br");
        encoded.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, payload.length);
        channel.writeOutbound(encoded);
        Object[] r = readResponse(channel);
        assertEquals("br", ((HttpResponse) r[0]).headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertArrayEquals(payload, (byte[]) r[1]);

        // A streamed response (static file, SSE) is never compressed.
        channel.writeInbound(get("/", "gzip"));
        HttpResponse streamed = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        streamed.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream");
        channel.writeOutbound(streamed, new io.netty.handler.codec.http.DefaultLastHttpContent(Unpooled.wrappedBuffer(payload)));
        r = readResponse(channel);
        assertNull(((HttpResponse) r[0]).headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertArrayEquals(payload, (byte[]) r[1]);
        channel.finishAndReleaseAll();
    }

    @Test
    void rejectsOutOfRangeSettings() {
        assertThrows(IllegalArgumentException.class, () -> new HttpResponseCompressor(0, 1024));
        assertThrows(IllegalArgumentException.class, () -> new HttpResponseCompressor(10, 1024));
        assertThrows(IllegalArgumentException.class, () -> new HttpResponseCompressor(6, -1));
        assertThrows(IllegalArgumentException.class, () -> new HttpResponseCompressor(6, 12, 22, 1024));
        assertThrows(IllegalArgumentException.class, () -> new HttpResponseCompressor(6, 5, 9, 1024));
        assertThrows(IllegalArgumentException.class, () -> new HttpResponseCompressor(6, 5, 25, 1024));
    }

    private static EmbeddedChannel brotliChannel() {
        return new EmbeddedChannel(new HttpResponseCompressor(6, 5, 16, 1024),
                new HttpObjectAggregator(1 << 20), new HttpRequestHandler(config));
    }

    private static String unbrotli(byte[] bytes) throws IOException {
        DirectDecompress result = Decoder.decompress(bytes);
        assertEquals(DecoderJNI.Status.DONE, result.getResultStatus());
        return new String(result.getDecompressedData(), StandardCharsets.UTF_8);
    }

    @Test
    void prefersBrotliWhenBothAreAccepted() throws IOException {
        assumeTrue(HttpResponseCompressor.isBrotliAvailable(), "brotli4j native library not available");
        EmbeddedChannel channel = brotliChannel();
        channel.writeInbound(get("/compress-large", "gzip, deflate, br"));
        Object[] r = readResponse(channel);
        HttpResponse head = (HttpResponse) r[0];
        byte[] body = (byte[]) r[1];

        assertEquals("br", head.headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertEquals(String.valueOf(body.length), head.headers().get(HttpHeaderNames.CONTENT_LENGTH));
        assertEquals(LARGE, unbrotli(body));
        channel.finishAndReleaseAll();
    }

    @Test
    void fallsBackToGzipWhenBrotliIsNotAcceptedOrRankedLower() throws IOException {
        assumeTrue(HttpResponseCompressor.isBrotliAvailable(), "brotli4j native library not available");
        EmbeddedChannel channel = brotliChannel();
        channel.writeInbound(get("/compress-large", "gzip"));
        channel.writeInbound(get("/compress-large", "br;q=0.5, gzip"));
        for (int i = 0; i < 2; i++) {
            Object[] r = readResponse(channel);
            assertEquals("gzip", ((HttpResponse) r[0]).headers().get(HttpHeaderNames.CONTENT_ENCODING));
            assertEquals(LARGE, gunzip((byte[]) r[1]));
        }
        channel.finishAndReleaseAll();
    }

    @Test
    void brotliDisabledOffersOnlyGzip() throws IOException {
        EmbeddedChannel channel = new EmbeddedChannel(
                new HttpResponseCompressor(6, HttpResponseCompressor.BROTLI_DISABLED, 22, 1024),
                new HttpObjectAggregator(1 << 20), new HttpRequestHandler(config));
        channel.writeInbound(get("/compress-large", "br, gzip"));
        Object[] r = readResponse(channel);
        assertEquals("gzip", ((HttpResponse) r[0]).headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertEquals(LARGE, gunzip((byte[]) r[1]));
        channel.finishAndReleaseAll();
    }
}

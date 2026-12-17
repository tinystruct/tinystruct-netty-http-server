package org.tinystruct.handler;

import io.netty.channel.DefaultFileRegion;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HttpStaticFileHandlerTest {

    private static final String BENCH_AE = "br;q=1, gzip;q=0.8";

    @TempDir
    Path dir;

    private byte[] css;

    @BeforeEach
    void files() throws Exception {
        css = "body{color:red}".repeat(200).getBytes();
        Files.write(dir.resolve("app.css"), css);
        Files.write(dir.resolve("app.css.gz"), new byte[]{1, 2, 3});
        Files.write(dir.resolve("app.css.br"), new byte[]{4, 5});
        Files.write(dir.resolve("only-br.js"), "x".getBytes());
        Files.write(dir.resolve("only-br.js.br"), new byte[]{9});
        Files.write(dir.resolve("logo.webp"), new byte[]{7, 7, 7});
    }

    /** What the handler wrote, or the request it passed on. */
    private static final class Result {
        HttpResponse response;
        byte[] body;
        FullHttpRequest passedOn;
    }

    private Result get(HttpStaticFileHandler handler, String uri, String acceptEncoding) throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(handler);
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
        if (acceptEncoding != null) {
            request.headers().set(HttpHeaderNames.ACCEPT_ENCODING, acceptEncoding);
        }
        channel.writeInbound(request);
        assertNull(channel.pipeline().get(ChunkedWriteHandler.class),
                "Plaintext HTTP/1.1 should not attach ChunkedWriteHandler");

        Result result = new Result();
        Object inbound = channel.readInbound();
        if (inbound instanceof FullHttpRequest) {
            result.passedOn = (FullHttpRequest) inbound;
            ReferenceCountUtil.release(inbound);
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        Object out;
        while ((out = channel.readOutbound()) != null) {
            if (out instanceof HttpResponse && result.response == null) {
                result.response = (HttpResponse) out;
            }
            if (out instanceof DefaultFileRegion region) {
                // Transferring after the handler returned fails if it closed the file too early.
                try (WritableByteChannel sink = Channels.newChannel(body)) {
                    long done = 0;
                    while (done < region.count()) {
                        done += region.transferTo(sink, done);
                    }
                }
            } else if (out instanceof HttpContent content) {
                byte[] bytes = new byte[content.content().readableBytes()];
                content.content().getBytes(content.content().readerIndex(), bytes);
                body.write(bytes);
            }
            ReferenceCountUtil.release(out);
        }
        result.body = body.toByteArray();
        channel.finishAndReleaseAll();
        return result;
    }

    private HttpStaticFileHandler handler(String prefix, String precompressed) {
        return new HttpStaticFileHandler(List.of(dir), prefix, precompressed);
    }

    @Test
    void gzipTwinIsServedFirstWithTheOriginalContentType() throws Exception {
        Result r = get(handler(null, "gzip,br"), "/app.css", BENCH_AE);
        assertEquals(HttpResponseStatus.OK, r.response.status());
        assertEquals("gzip", r.response.headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertEquals("text/css", r.response.headers().get(HttpHeaderNames.CONTENT_TYPE));
        assertEquals("3", r.response.headers().get(HttpHeaderNames.CONTENT_LENGTH));
        assertEquals("Accept-Encoding", r.response.headers().get(HttpHeaderNames.VARY));
        assertArrayEquals(new byte[]{1, 2, 3}, r.body);
    }

    @Test
    void orderOfPreferenceIsConfigurable() throws Exception {
        Result r = get(handler(null, "br,gzip"), "/app.css", BENCH_AE);
        assertEquals("br", r.response.headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertArrayEquals(new byte[]{4, 5}, r.body);
    }

    @Test
    void refusedOrMissingEncodingsFallBack() throws Exception {
        HttpStaticFileHandler h = handler(null, "gzip,br");
        assertEquals("br", get(h, "/app.css", "gzip;q=0, br").response.headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertEquals("br", get(h, "/only-br.js", BENCH_AE).response.headers().get(HttpHeaderNames.CONTENT_ENCODING));

        Result refused = get(h, "/app.css", "gzip;q=0, br;q=0");
        assertNull(refused.response.headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertArrayEquals(css, refused.body);

        Result none = get(h, "/app.css", null);
        assertNull(none.response.headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertEquals("Accept-Encoding", none.response.headers().get(HttpHeaderNames.VARY));
        assertArrayEquals(css, none.body);

        Result binary = get(h, "/logo.webp", BENCH_AE);
        assertNull(binary.response.headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertEquals("image/webp", binary.response.headers().get(HttpHeaderNames.CONTENT_TYPE));
    }

    @Test
    void precompressionCanBeTurnedOff() throws Exception {
        Result r = get(handler(null, null), "/app.css", BENCH_AE);
        assertNull(r.response.headers().get(HttpHeaderNames.CONTENT_ENCODING));
        assertNull(r.response.headers().get(HttpHeaderNames.VARY));
        assertArrayEquals(css, r.body);
    }

    @Test
    void prefixMountsTheDirectoryAndLeavesOtherUrlsToTheApplication() throws Exception {
        HttpStaticFileHandler h = handler("/static/", "gzip,br");
        Result served = get(h, "/static/app.css", null);
        assertNotNull(served.response);
        assertArrayEquals(css, served.body);

        Result other = get(h, "/app.css", null);
        assertNull(other.response, "outside the mount point nothing is served");
        assertNotNull(other.passedOn);

        assertNotNull(get(h, "/baseline11", null).passedOn);
        assertNotNull(get(h, "/staticfoo/app.css", null).passedOn);
        assertNotNull(get(h, "/static/missing.css", null).passedOn);
        assertEquals(HttpResponseStatus.FORBIDDEN, get(h, "/static/../pom.xml", null).response.status());
    }

    @Test
    void acceptEncodingParsing() {
        assertTrue(HttpStaticFileHandler.acceptsEncoding(BENCH_AE, "gzip"));
        assertTrue(HttpStaticFileHandler.acceptsEncoding(BENCH_AE, "br"));
        assertFalse(HttpStaticFileHandler.acceptsEncoding("gzip;q=0", "gzip"));
        assertFalse(HttpStaticFileHandler.acceptsEncoding("gzip; q=0.000, br", "gzip"));
        assertTrue(HttpStaticFileHandler.acceptsEncoding("gzip; q=0.000, br", "br"));
        assertTrue(HttpStaticFileHandler.acceptsEncoding("GZIP;Q=0.5", "gzip"));
        assertTrue(HttpStaticFileHandler.acceptsEncoding("*", "br"));
        assertFalse(HttpStaticFileHandler.acceptsEncoding("*, gzip;q=0", "gzip"));
        assertFalse(HttpStaticFileHandler.acceptsEncoding("identity", "gzip"));
        assertFalse(HttpStaticFileHandler.acceptsEncoding("x-gzip", "gzip"));
        assertFalse(HttpStaticFileHandler.acceptsEncoding("", "gzip"));
    }

    @Test
    void contentTypesOfTheCommonStaticFiles() {
        assertEquals("text/css", HttpStaticFileHandler.contentTypeOf("reset.css"));
        assertEquals("application/javascript", HttpStaticFileHandler.contentTypeOf("app.js"));
        assertEquals("application/json", HttpStaticFileHandler.contentTypeOf("manifest.json"));
        assertEquals("image/svg+xml", HttpStaticFileHandler.contentTypeOf("logo.svg"));
        assertEquals("font/woff2", HttpStaticFileHandler.contentTypeOf("bold.woff2"));
        assertEquals("image/webp", HttpStaticFileHandler.contentTypeOf("hero.webp"));
    }
}

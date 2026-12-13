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
package org.tinystruct.handler;

import io.netty.handler.codec.compression.Brotli;
import io.netty.handler.codec.compression.BrotliMode;
import io.netty.handler.codec.compression.CompressionOptions;
import io.netty.handler.codec.compression.StandardCompressionOptions;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContentCompressor;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.util.AsciiString;

import java.util.Locale;

/**
 * Response compression driven by the request's {@code Accept-Encoding}: Brotli ({@code br}) when
 * brotli4j is on the classpath and Brotli is enabled, plus gzip and deflate.
 *
 * <p>Built on Netty's {@link HttpContentCompressor}, which picks the encoding with the highest
 * client q-value and prefers {@code br} over gzip on a tie. It is restricted to responses that are
 * safe to compress in this server:</p>
 * <ul>
 *   <li>Only {@link FullHttpResponse}s, i.e. what actions return. Streamed responses (static files
 *       sent as a {@code FileRegion}, SSE) pass through untouched, because a {@code FileRegion}
 *       cannot be compressed and SSE events must reach the client as they are written.</li>
 *   <li>Text-like content types ({@code text/*} except SSE, JSON, JavaScript, XML, SVG); binary
 *       bodies are left as they are.</li>
 *   <li>Bodies of at least {@code minLength} bytes.</li>
 *   <li>Responses that do not already carry a {@code Content-Encoding}.</li>
 * </ul>
 * <p>Eligible responses get {@code Vary: Accept-Encoding}, compressed or not, so caches keep the
 * variants apart. The handler is stateful and must be created once per channel, between
 * {@code HttpServerCodec} and {@code HttpObjectAggregator}.</p>
 */
public class HttpResponseCompressor extends HttpContentCompressor {
    public static final int DEFAULT_LEVEL = 6;
    public static final int DEFAULT_MIN_LENGTH = 1024;
    /** Netty's own Brotli defaults. */
    public static final int DEFAULT_BROTLI_QUALITY = 4;
    public static final int DEFAULT_BROTLI_WINDOW = 22;
    /** Pass as the Brotli quality to offer only gzip and deflate. */
    public static final int BROTLI_DISABLED = -1;

    private static final AsciiString ACCEPT_ENCODING = AsciiString.cached("Accept-Encoding");
    private static final int WINDOW_BITS = 15;
    private static final int MEM_LEVEL = 8;

    private final int minLength;

    /**
     * gzip and deflate only.
     *
     * @param level     zlib compression level, 1 (fastest) to 9 (smallest)
     * @param minLength smallest body, in bytes, that is compressed
     */
    public HttpResponseCompressor(int level, int minLength) {
        this(level, BROTLI_DISABLED, DEFAULT_BROTLI_WINDOW, minLength);
    }

    /**
     * @param level         zlib compression level, 1 (fastest) to 9 (smallest)
     * @param brotliQuality Brotli quality, 0 (fastest) to 11 (smallest), or {@link #BROTLI_DISABLED};
     *                      ignored when brotli4j is not available
     * @param brotliWindow  Brotli window as log2 of its size, 10 to 24. A window no larger than the
     *                      typical response is much cheaper per response at quality 5 and above.
     * @param minLength     smallest body, in bytes, that is compressed
     */
    public HttpResponseCompressor(int level, int brotliQuality, int brotliWindow, int minLength) {
        super(0, options(level, brotliQuality, brotliWindow));
        if (minLength < 0) {
            throw new IllegalArgumentException("minLength must not be negative: " + minLength);
        }
        this.minLength = minLength;
    }

    /**
     * Whether Brotli can be offered: brotli4j and its native library for this platform loaded.
     */
    public static boolean isBrotliAvailable() {
        try {
            return Brotli.isAvailable();
        } catch (Throwable t) { // NoClassDefFoundError when brotli4j is absent
            return false;
        }
    }

    private static CompressionOptions[] options(int level, int brotliQuality, int brotliWindow) {
        if (level < 1 || level > 9) {
            throw new IllegalArgumentException("compression level must be between 1 and 9: " + level);
        }
        CompressionOptions gzip = StandardCompressionOptions.gzip(level, WINDOW_BITS, MEM_LEVEL);
        CompressionOptions deflate = StandardCompressionOptions.deflate(level, WINDOW_BITS, MEM_LEVEL);
        if (brotliQuality == BROTLI_DISABLED) {
            return new CompressionOptions[]{gzip, deflate};
        }
        if (brotliQuality < 0 || brotliQuality > 11) {
            throw new IllegalArgumentException("Brotli quality must be between 0 and 11: " + brotliQuality);
        }
        if (brotliWindow < 10 || brotliWindow > 24) {
            throw new IllegalArgumentException("Brotli window must be between 10 and 24: " + brotliWindow);
        }
        if (!isBrotliAvailable()) {
            return new CompressionOptions[]{gzip, deflate};
        }
        // Only reached with brotli4j loaded: BrotliOptions links against its classes.
        return new CompressionOptions[]{
                StandardCompressionOptions.brotli(brotliQuality, brotliWindow, BrotliMode.TEXT), gzip, deflate};
    }

    @Override
    protected Result beginEncode(HttpResponse response, String acceptEncoding) throws Exception {
        if (!(response instanceof FullHttpResponse)) {
            return null;
        }
        /*
         * Check body length before inspecting Content-Type or Content-Encoding headers so small
         * responses (e.g. plain-text or small JSON payloads) bypass header lookup and string
         * normalization completely.
         */
        if (((FullHttpResponse) response).content().readableBytes() < this.minLength) {
            return null;
        }
        HttpHeaders headers = response.headers();
        if (headers.contains(HttpHeaderNames.CONTENT_ENCODING)
                || !isCompressible(headers.get(HttpHeaderNames.CONTENT_TYPE))) {
            return null;
        }
        if (!headers.containsValue(HttpHeaderNames.VARY, ACCEPT_ENCODING, true)) {
            headers.add(HttpHeaderNames.VARY, ACCEPT_ENCODING);
        }
        return super.beginEncode(response, acceptEncoding);
    }

    /**
     * Text-like types only: binary bodies (octet-stream, images, archives) are usually already
     * compressed or random, so compressing them costs CPU and can make them larger.
     */
    static boolean isCompressible(String contentType) {
        if (contentType == null) {
            return false;
        }
        int semi = contentType.indexOf(';');
        String type = (semi >= 0 ? contentType.substring(0, semi) : contentType).trim().toLowerCase(Locale.ROOT);
        if (type.startsWith("text/")) {
            return !type.equals("text/event-stream");
        }
        switch (type) {
            case "application/json":
            case "application/javascript":
            case "application/xml":
            case "application/xhtml+xml":
            case "application/x-www-form-urlencoded":
            case "image/svg+xml":
                return true;
            default:
                return type.endsWith("+json") || type.endsWith("+xml");
        }
    }
}

/*
 * Copyright 2012 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package org.tinystruct.handler;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.stream.ChunkedFile;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.util.AsciiString;
import io.netty.util.CharsetUtil;
import io.netty.util.internal.SystemPropertyUtil;
import jakarta.activation.MimetypesFileTypeMap;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

import static io.netty.handler.codec.http.HttpMethod.GET;
import static io.netty.handler.codec.http.HttpResponseStatus.*;
import static io.netty.handler.codec.http.HttpVersion.HTTP_1_0;
import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;

/**
 * Serves files from one or more static directories. It implements {@code If-Modified-Since}
 * (<a href="https://tools.ietf.org/html/rfc2616#section-14.25">RFC 2616</a>), and serves the
 * pre-compressed {@code .gz}/{@code .br} file next to the requested one when the client accepts
 * that encoding.
 * <p>
 * Configuration ({@code application.properties}):
 * <ul>
 *   <li>{@code server.static.enabled} - {@code true} (default) or {@code false}</li>
 *   <li>{@code server.static.dir} / {@code server.static.dirs} - directory or {@code ,}/{@code ;}
 *       separated directories, relative to the working directory or absolute (default
 *       {@code static}). The working directory itself and its parents are refused.</li>
 *   <li>{@code server.static.prefix} - URL path the directories are mounted at, e.g. {@code /static}.
 *       When set, only requests under it reach this handler and the prefix is stripped before the
 *       file is looked up, so {@code /static/app.js} is {@code <dir>/app.js}; every other request
 *       goes straight to the application without a file lookup. When unset (default) every GET is
 *       looked up, at the directory root and under the directory's own name.</li>
 *   <li>{@code server.static.precompressed} - encodings to look for, in order of preference
 *       ({@code gzip}, {@code br}), comma separated; {@code none} disables it. Default
 *       {@code gzip,br}. A twin is used only when the client accepts its encoding (a q-value of 0
 *       refuses it) and it is a regular file, not a link. The response keeps the original file's
 *       {@code Content-Type}.</li>
 * </ul>
 * Files are read from disk on every request, so a replaced file is served at once.
 */
@ChannelHandler.Sharable
public class HttpStaticFileHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    public static final String HTTP_DATE_FORMAT = "EEE, dd MMM yyyy HH:mm:ss zzz";
    public static final String HTTP_DATE_GMT_TIMEZONE = "GMT";
    public static final int HTTP_CACHE_SECONDS = 60;
    public static final String DEFAULT_STATIC_DIR = "static";
    public static final String DEFAULT_PRECOMPRESSED = "gzip,br";
    private static final Path WORK_DIR = Paths.get(SystemPropertyUtil.get("user.dir")).toAbsolutePath().normalize();
    private static final Logger logger = Logger.getLogger(HttpStaticFileHandler.class.getName());

    /** Thread-safe HTTP-date formatter (RFC 9110 IMF-fixdate). */
    private static final DateTimeFormatter HTTP_DATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);
    /** One TLS record carries at most 16 KB of plaintext, so a chunk fills one record. */
    private static final int TLS_CHUNK_SIZE = 16 * 1024;
    private static final AsciiString ACCEPT_ENCODING_VALUE = AsciiString.cached("Accept-Encoding");

    /** Loaded once: {@link MimetypesFileTypeMap#getContentType} is synchronized, so it is only asked once per extension. */
    private static final MimetypesFileTypeMap MIME_TYPES = loadMimeTypes();
    private static final ConcurrentHashMap<String, String> CONTENT_TYPES = new ConcurrentHashMap<>();
    private static final int CONTENT_TYPE_CACHE_LIMIT = 512;

    /** Date and Expires header values, rebuilt at most once per second. */
    private static volatile DateHeaders dateHeaders = new DateHeaders(0);

    /**
     * The directories whose content may be served. Empty disables static serving.
     */
    private final List<Path> baseDirs;
    /** {@link #baseDirs} with links resolved, computed once instead of per request. */
    private final List<Path> baseRealDirs;
    /** URL mount point without trailing slash (e.g. {@code /static}), or {@code null}. */
    private final String urlPrefix;
    private final String[] encodings;
    private final String[] suffixes;

    public HttpStaticFileHandler() {
        this(DEFAULT_STATIC_DIR);
    }

    /**
     * @param staticDirs directory or comma/semicolon-separated directories to serve files from.
     *                   They must never be the working directory itself, otherwise the project sources,
     *                   configuration and credentials would become downloadable.
     */
    public HttpStaticFileHandler(String staticDirs) {
        this(resolveBaseDirs(staticDirs));
    }

    public HttpStaticFileHandler(List<Path> baseDirs) {
        this(baseDirs, null, DEFAULT_PRECOMPRESSED);
    }

    /**
     * @param baseDirs      directories to serve, as returned by {@link #resolveBaseDirs(String)}
     * @param urlPrefix     URL mount point such as {@code /static}, or {@code null}/empty for none
     * @param precompressed encodings to look for in order of preference ({@code gzip,br}), or
     *                      {@code null}/{@code none} to serve only the files themselves
     */
    public HttpStaticFileHandler(List<Path> baseDirs, String urlPrefix, String precompressed) {
        this.baseDirs = baseDirs != null ? baseDirs : Collections.emptyList();
        List<Path> real = new ArrayList<>(this.baseDirs.size());
        for (Path dir : this.baseDirs) {
            try {
                real.add(dir.toRealPath());
            } catch (IOException e) {
                real.add(dir);
            }
        }
        this.baseRealDirs = Collections.unmodifiableList(real);
        this.urlPrefix = normalizePrefix(urlPrefix);

        List<String> enc = new ArrayList<>(2);
        List<String> suf = new ArrayList<>(2);
        if (precompressed != null) {
            for (String e : precompressed.split(",")) {
                String name = e.trim().toLowerCase(Locale.ROOT);
                if (("gzip".equals(name) || "br".equals(name)) && !enc.contains(name)) {
                    enc.add(name);
                    suf.add("gzip".equals(name) ? ".gz" : ".br");
                }
            }
        }
        this.encodings = enc.toArray(new String[0]);
        this.suffixes = suf.toArray(new String[0]);
    }

    private static String normalizePrefix(String prefix) {
        if (prefix == null) return null;
        String p = prefix.trim();
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.isEmpty()) return null;
        return p.startsWith("/") ? p : "/" + p;
    }

    public static List<Path> resolveBaseDirs(String staticDirs) {
        String dirStr = (staticDirs == null || staticDirs.trim().isEmpty()) ? DEFAULT_STATIC_DIR : staticDirs.trim();
        String[] dirs = dirStr.split("[,;]");
        List<Path> list = new ArrayList<>(dirs.length);
        for (String dir : dirs) {
            dir = dir.trim();
            if (dir.isEmpty()) continue;
            Path base = WORK_DIR.resolve(dir).toAbsolutePath().normalize();
            if (WORK_DIR.startsWith(base)) {
                if (!staticDirWarned) {
                    staticDirWarned = true;
                    logger.warning("server.static.dir must not be the working directory or one of its parents; static file serving is disabled for: " + dir);
                }
                continue;
            }
            if (Files.isDirectory(base)) {
                list.add(base);
            }
        }
        return Collections.unmodifiableList(list);
    }

    private static volatile boolean staticDirWarned = false;

    /**
     * Resolves a decoded request path to a regular file inside one of {@link #baseDirs}, or returns {@code null}.
     */
    private Path sanitizeUri(String decoded) {
        if (baseDirs.isEmpty() || decoded == null || decoded.isEmpty() || decoded.charAt(0) != '/' || decoded.length() > 2048) {
            return null;
        }

        String relative = decoded.substring(1).replace('\\', '/');
        // ':' covers drive letters and NTFS alternate data streams (file::$DATA)
        if (relative.isEmpty() || relative.indexOf('\0') >= 0 || relative.indexOf(':') >= 0) {
            return null;
        }

        // With a mount point the path is relative to the directory only; without one the directory
        // is also reachable under its own name (WORK_DIR root), as before.
        int roots = this.urlPrefix != null ? 1 : 2;
        for (int d = 0; d < baseDirs.size(); d++) {
            Path baseDir = baseDirs.get(d);
            for (int r = 0; r < roots; r++) {
                Path root = (r == 0) ? baseDir : WORK_DIR;
                Path requested;
                try {
                    requested = root.resolve(relative).normalize();
                } catch (InvalidPathException e) {
                    continue;
                }
                if (!requested.startsWith(baseDir) || requested.equals(baseDir)) {
                    continue;
                }

                boolean invalid = false;
                for (Path part : baseDir.relativize(requested)) {
                    String name = part.toString();
                    // Never serve hidden files or folders (.git, .env, ...), and reject Windows
                    // trailing dot/space aliases ("secret.txt." resolves to "secret.txt").
                    if (name.startsWith(".") || name.endsWith(".") || name.endsWith(" ")) {
                        invalid = true;
                        break;
                    }
                }
                if (invalid) {
                    continue;
                }

                // Resolve symlinks so a link inside the directory cannot point outside of it.
                try {
                    if (Files.isRegularFile(requested) && requested.toRealPath().startsWith(baseRealDirs.get(d))) {
                        return requested;
                    }
                } catch (IOException ignored) {
                }
            }
        }
        return null;
    }

    private static boolean isForbiddenPath(String decoded) {
        if (decoded == null || decoded.isEmpty() || decoded.length() > 2048) {
            return true;
        }
        if (decoded.indexOf('\0') >= 0) {
            return true;
        }
        int len = decoded.length();
        int segStart = (decoded.charAt(0) == '/' || decoded.charAt(0) == '\\') ? 1 : 0;
        for (int i = segStart; i <= len; i++) {
            if (i == len || decoded.charAt(i) == '/' || decoded.charAt(i) == '\\') {
                int segLen = i - segStart;
                if (segLen == 1 && decoded.charAt(segStart) == '.') {
                    return true;
                }
                if (segLen == 2 && decoded.charAt(segStart) == '.' && decoded.charAt(segStart + 1) == '.') {
                    return true;
                }
                segStart = i + 1;
            }
        }
        return false;
    }

    private static boolean isProjectRootFile(String decoded) {
        if (decoded == null || decoded.isEmpty()) return false;
        String relative = decoded.startsWith("/") ? decoded.substring(1) : decoded;
        if (relative.indexOf('\\') >= 0) {
            relative = relative.replace('\\', '/');
        }
        if (relative.isEmpty() || relative.indexOf(':') >= 0 || relative.indexOf('\0') >= 0) return false;
        try {
            Path candidate = WORK_DIR.resolve(relative).normalize();
            if (candidate.startsWith(WORK_DIR) && !candidate.equals(WORK_DIR)) {
                return Files.isRegularFile(candidate);
            }
        } catch (InvalidPathException ignored) {
        }
        return false;
    }

    /** Date and Expires values for one second. */
    private static final class DateHeaders {
        final long second;
        final String date;
        final String expires;

        DateHeaders(long second) {
            this.second = second;
            this.date = HTTP_DATE.format(Instant.ofEpochSecond(second));
            this.expires = HTTP_DATE.format(Instant.ofEpochSecond(second + HTTP_CACHE_SECONDS));
        }
    }

    private static DateHeaders currentDateHeaders() {
        long now = System.currentTimeMillis() / 1000;
        DateHeaders h = dateHeaders;
        if (h.second != now) {
            h = new DateHeaders(now);
            dateHeaders = h;
        }
        return h;
    }

    /**
     * Sets the Date header for the HTTP response
     *
     * @param response HTTP response
     */
    private static void setDateHeader(FullHttpResponse response) {
        response.headers().set(HttpHeaderNames.DATE, currentDateHeaders().date);
    }

    /**
     * Sets the Date and Cache headers for the HTTP Response
     *
     * @param response    HTTP response
     * @param fileToCache file whose modification time is sent
     */
    private static void setDateAndCacheHeaders(HttpResponse response, File fileToCache) {
        DateHeaders h = currentDateHeaders();
        HttpHeaders headers = response.headers();
        headers.set(HttpHeaderNames.DATE, h.date);
        headers.set(HttpHeaderNames.EXPIRES, h.expires);
        headers.set(HttpHeaderNames.CACHE_CONTROL, "private, max-age=" + HTTP_CACHE_SECONDS);
        headers.set(HttpHeaderNames.LAST_MODIFIED, HTTP_DATE.format(Instant.ofEpochMilli(fileToCache.lastModified())));
    }

    private static MimetypesFileTypeMap loadMimeTypes() {
        try (InputStream in = HttpStaticFileHandler.class.getResourceAsStream("/META-INF/mime.types")) {
            return in != null ? new MimetypesFileTypeMap(in) : new MimetypesFileTypeMap();
        } catch (Exception e) {
            return new MimetypesFileTypeMap();
        }
    }

    /**
     * Content type for a file name, looked up once per extension and cached.
     */
    static String contentTypeOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String ext = dot >= 0 ? fileName.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        String cached = CONTENT_TYPES.get(ext);
        if (cached != null) {
            return cached;
        }
        String type = lookupContentType(fileName);
        if (CONTENT_TYPES.size() < CONTENT_TYPE_CACHE_LIMIT) {
            CONTENT_TYPES.putIfAbsent(ext, type);
        }
        return type;
    }

    private static String lookupContentType(String fileName) {
        String contentType = null;
        try {
            contentType = MIME_TYPES.getContentType(fileName);
        } catch (Exception e) {
            // fall through to the platform lookup
        }

        if (contentType == null || contentType.equalsIgnoreCase("application/octet-stream")) {
            try {
                // A name with two dots would otherwise be probed by its first extension.
                int first = fileName.indexOf('.');
                String name = first >= 0
                        ? fileName.substring(0, first) + fileName.substring(fileName.lastIndexOf('.'))
                        : fileName;
                contentType = Files.probeContentType(Path.of(name));
            } catch (IOException | InvalidPathException e) {
                // fall back to octet-stream
            }
        }

        return contentType != null ? contentType : "application/octet-stream";
    }

    /**
     * Whether {@code ae} (an {@code Accept-Encoding} value) accepts {@code coding} or {@code *}
     * with a q-value above 0 (RFC 9110 section 12.5.3): {@code gzip;q=0} refuses gzip, and an
     * explicit entry wins over {@code *}. One index scan, no allocation: it runs per request.
     */
    static boolean acceptsEncoding(String ae, String coding) {
        int len = ae.length();
        int clen = coding.length();
        boolean wildcard = false;
        int i = 0;
        while (i < len) {
            while (i < len && (ae.charAt(i) == ' ' || ae.charAt(i) == '\t' || ae.charAt(i) == ',')) i++;
            int tokStart = i;
            while (i < len && ae.charAt(i) != ',' && ae.charAt(i) != ';'
                    && ae.charAt(i) != ' ' && ae.charAt(i) != '\t') i++;
            int tokEnd = i;
            boolean zero = false;
            // parameters up to the next ',': only q matters
            while (i < len && ae.charAt(i) != ',') {
                char c = ae.charAt(i);
                if ((c == 'q' || c == 'Q') && i > 0 && (ae.charAt(i - 1) == ';' || ae.charAt(i - 1) == ' ')) {
                    int j = i + 1;
                    while (j < len && ae.charAt(j) == ' ') j++;
                    if (j < len && ae.charAt(j) == '=') {
                        j++;
                        while (j < len && ae.charAt(j) == ' ') j++;
                        zero = isZeroQ(ae, j, len);
                    }
                }
                i++;
            }
            int tlen = tokEnd - tokStart;
            if (tlen == clen && ae.regionMatches(true, tokStart, coding, 0, clen)) {
                return !zero;
            }
            if (tlen == 1 && ae.charAt(tokStart) == '*') {
                wildcard = !zero;
            }
        }
        return wildcard;
    }

    /** Whether the q-value starting at {@code j} is 0 ({@code 0}, {@code 0.}, {@code 0.000}). */
    private static boolean isZeroQ(String s, int j, int len) {
        if (j >= len || s.charAt(j) != '0') {
            return false;
        }
        j++;
        if (j < len && s.charAt(j) == '.') {
            j++;
            while (j < len && s.charAt(j) == '0') j++;
        }
        return j >= len || s.charAt(j) == ',' || s.charAt(j) == ';' || s.charAt(j) == ' ' || s.charAt(j) == '\t';
    }

    @Override
    public void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) throws Exception {
        if (!request.decoderResult().isSuccess()) {
            request.retain();
            ctx.fireChannelRead(request);
            return;
        }

        if (!GET.equals(request.method())) {
            request.retain();
            ctx.fireChannelRead(request);
            return;
        }

        // Fast-path plain URIs without query strings or percent-encoding to avoid allocating QueryStringDecoder.
        final String rawUri = request.uri();
        String uriPath;
        if (rawUri != null && rawUri.indexOf('?') < 0 && rawUri.indexOf('%') < 0) {
            uriPath = rawUri;
        } else {
            try {
                uriPath = new QueryStringDecoder(rawUri).path();
            } catch (IllegalArgumentException e) {
                request.retain();
                ctx.fireChannelRead(request);
                return;
            }
        }

        if (uriPath == null || uriPath.isEmpty() || uriPath.equals("/")) {
            request.retain();
            ctx.fireChannelRead(request);
            return;
        }

        if ("/favicon.ico".equals(uriPath)) {
            final Path faviconPath = this.urlPrefix == null ? sanitizeUri(uriPath) : null;
            if (faviconPath != null && Files.isRegularFile(faviconPath)) {
                // fall through to serve static favicon
            } else {
                try (InputStream stream = getClass().getResourceAsStream("/favicon.ico")) {
                    if (stream != null) {
                        ReadableByteChannel channel = Channels.newChannel(stream);
                        ByteBuffer buffer = ByteBuffer.allocate(stream.available());
                        channel.read(buffer);
                        buffer.rewind();

                        ByteBuf buf = Unpooled.wrappedBuffer(buffer);
                        FullHttpResponse response = new DefaultFullHttpResponse(
                                HttpVersion.HTTP_1_1, HttpResponseStatus.OK, buf);
                        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "image/x-icon");
                        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, buf.readableBytes());

                        sendAndCleanupConnection(ctx, request, response);
                        return;
                    }
                } catch (Exception e) {
                    sendError(ctx, request, INTERNAL_SERVER_ERROR);
                    return;
                }
            }
        }

        // With a mount point, anything outside it is the application's: no file lookup at all.
        String lookupPath = uriPath;
        if (this.urlPrefix != null && !"/favicon.ico".equals(uriPath)) {
            int plen = this.urlPrefix.length();
            if (!uriPath.startsWith(this.urlPrefix) || uriPath.length() <= plen + 1 || uriPath.charAt(plen) != '/') {
                request.retain();
                ctx.fireChannelRead(request);
                return;
            }
            lookupPath = uriPath.substring(plen);
        }

        // Reject path traversal, illegal characters, and hidden files with 403 Forbidden
        if (isForbiddenPath(lookupPath)) {
            logger.warning("Rejected forbidden file access attempt: " + uriPath);
            sendError(ctx, request, HttpResponseStatus.FORBIDDEN);
            return;
        }

        final Path path = sanitizeUri(lookupPath);
        if (path == null) {
            // Forbid any direct download of files that exist in the project root directory
            if (this.urlPrefix == null && isProjectRootFile(uriPath)) {
                logger.warning("Rejected attempt to download project root file: " + uriPath);
                sendError(ctx, request, HttpResponseStatus.FORBIDDEN);
                return;
            }

            request.retain();
            ctx.fireChannelRead(request);
            return;
        }

        // Pre-compressed twin, in the configured order, when the client accepts its encoding.
        File file = path.toFile();
        String contentEncoding = null;
        if (this.encodings.length > 0) {
            String ae = request.headers().get(HttpHeaderNames.ACCEPT_ENCODING);
            if (ae != null && !ae.isEmpty()) {
                String fileName = path.getFileName().toString();
                for (int i = 0; i < this.encodings.length; i++) {
                    if (!acceptsEncoding(ae, this.encodings[i])) continue;
                    Path twin = path.resolveSibling(fileName + this.suffixes[i]);
                    // Not following links: the requested file's real path was checked, its twin's is not.
                    if (Files.isRegularFile(twin, LinkOption.NOFOLLOW_LINKS)) {
                        file = twin.toFile();
                        contentEncoding = this.encodings[i];
                        break;
                    }
                }
            }
        }

        // Cache Validation
        String ifModifiedSince = request.headers().get(HttpHeaderNames.IF_MODIFIED_SINCE);
        if (ifModifiedSince != null && !ifModifiedSince.isEmpty()) {
            try {
                long ifModifiedSinceSeconds = ZonedDateTime.parse(ifModifiedSince, HTTP_DATE).toEpochSecond();
                // Only compare up to the second because the datetime format we send to the client
                // does not have milliseconds
                if (ifModifiedSinceSeconds == file.lastModified() / 1000) {
                    this.sendNotModified(ctx, request);
                    return;
                }
            } catch (DateTimeParseException ignored) {
                // not a date we sent: serve the file
            }
        }

        // Decide whether to close the connection or not.
        final boolean keepAlive = HttpUtil.isKeepAlive(request);

        // Write the content. The file is not closed here: the transfer is asynchronous, and the
        // DefaultFileRegion (on release) or ChunkedFile (when the last chunk is read) closes it.
        RandomAccessFile raf;
        try {
            raf = new RandomAccessFile(file, "r");
        } catch (FileNotFoundException ignore) {
            this.sendError(ctx, request, NOT_FOUND);
            return;
        }
        ChannelFuture lastContentFuture;
        try {
            long fileLength = raf.length();

            HttpResponse response = new DefaultHttpResponse(HTTP_1_1, OK);
            HttpUtil.setContentLength(response, fileLength);
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentTypeOf(path.getFileName().toString()));
            if (contentEncoding != null) {
                response.headers().set(HttpHeaderNames.CONTENT_ENCODING, contentEncoding);
            }
            if (this.encodings.length > 0) {
                // The body depends on Accept-Encoding whenever twins may be served.
                response.headers().set(HttpHeaderNames.VARY, ACCEPT_ENCODING_VALUE);
            }
            setDateAndCacheHeaders(response, file);

            if (!keepAlive) {
                response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            } else if (request.protocolVersion().equals(HTTP_1_0)) {
                response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            }

            // A FileRegion needs the raw socket: not under TLS, and not on an HTTP/2 stream, whose
            // pipeline has no SslHandler (that sits on the parent connection) but encodes frames.
            // The instanceof check comes first so HTTP/2 streams skip the pipeline scan.
            final boolean useFileRegion = !(ctx.channel() instanceof Http2StreamChannel)
                    && ctx.pipeline().get(SslHandler.class) == null;
            if (!useFileRegion && ctx.pipeline().get(ChunkedWriteHandler.class) == null) {
                // Attach lazily: plaintext HTTP/1.1 never gets it, and a TLS/HTTP/2 channel only
                // routes outbound responses through its PendingWrite queue once it has served a
                // static file. It then stays for the channel's lifetime, since a chunked transfer
                // may still be in flight when the next response is written.
                ctx.pipeline().addBefore(ctx.name(), null, new ChunkedWriteHandler());
            }

            // Write the initial line and the header.
            ctx.write(response);

            if (useFileRegion) {
                ctx.write(new DefaultFileRegion(raf.getChannel(), 0, fileLength));
                // Write the end marker.
                lastContentFuture = ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
            } else {
                // HttpChunkedInput writes the end marker (LastHttpContent) for us.
                lastContentFuture = ctx.writeAndFlush(
                        new HttpChunkedInput(new ChunkedFile(raf, 0, fileLength, TLS_CHUNK_SIZE)));
            }
        } catch (IOException | RuntimeException e) {
            // Failed before the file was handed to Netty.
            try {
                raf.close();
            } catch (IOException ignored) {
            }
            throw e;
        }

        // Decide whether to close the connection or not.
        if (!keepAlive) {
            // Close the connection when the whole content is written out.
            lastContentFuture.addListener(ChannelFutureListener.CLOSE);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        // Resets and broken pipes are the client going away: log quietly and close, since
        // there is nobody left to send an error page to.
        if (cause instanceof java.io.IOException) {
            logger.log(Level.FINE, "Connection closed by peer: " + cause.getMessage());
            ctx.close();
            return;
        }
        logger.log(Level.SEVERE, "Exception caught!", cause);
        if (ctx.channel().isActive()) {
            sendError(ctx, null, INTERNAL_SERVER_ERROR);
        }
    }

    private void sendError(ChannelHandlerContext ctx, FullHttpRequest request, HttpResponseStatus status) {
        FullHttpResponse response = new DefaultFullHttpResponse(
                HTTP_1_1, status, Unpooled.copiedBuffer("Failure: " + status + "\r\n", CharsetUtil.UTF_8));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=UTF-8");

        this.sendAndCleanupConnection(ctx, request, response);
    }

    /**
     * When file timestamp is the same as what the browser is sending up, send a "304 Not Modified"
     *
     * @param ctx Context
     */
    private void sendNotModified(ChannelHandlerContext ctx, FullHttpRequest request) {
        FullHttpResponse response = new DefaultFullHttpResponse(HTTP_1_1, NOT_MODIFIED, Unpooled.EMPTY_BUFFER);
        setDateHeader(response);

        this.sendAndCleanupConnection(ctx, request, response);
    }

    /**
     * If Keep-Alive is disabled, attaches "Connection: close" header to the response
     * and closes the connection after the response being sent.
     */
    private void sendAndCleanupConnection(ChannelHandlerContext ctx, FullHttpRequest request, FullHttpResponse response) {
        final boolean keepAlive = request != null && HttpUtil.isKeepAlive(request);
        HttpUtil.setContentLength(response, response.content().readableBytes());
        if (!keepAlive) {
            // We're going to close the connection as soon as the response is sent,
            // so we should also make it clear for the client.
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        } else if (request.protocolVersion().equals(HTTP_1_0)) {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        }

        ChannelFuture flushPromise = ctx.writeAndFlush(response);

        if (!keepAlive) {
            // Close the connection as soon as the response is sent.
            flushPromise.addListener(ChannelFutureListener.CLOSE);
        }
    }
}

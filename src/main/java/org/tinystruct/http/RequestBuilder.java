package org.tinystruct.http;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;
import io.netty.handler.codec.http.multipart.*;
import io.netty.util.CharsetUtil;
import org.tinystruct.data.Attachment;
import org.tinystruct.data.FileEntity;

import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.*;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.tinystruct.http.Constants.JSESSIONID;

public class RequestBuilder extends RequestWrapper<FullHttpRequest, InputStream> {
    private final SessionManager manager = SessionManager.getInstance();
    private Headers headers;
    private final Cookie[] cookies;
    private HashMap<String, List<String>> params;
    private final boolean secure;
    private List<FileEntity> attachments;
    private String query;
    private final String path;
    private Version version;
    private Method method;
    private String uri;
    // JSESSIONID sent by the client; trusted only if that session exists on the server
    private String sessionId;
    private Session session;
    private boolean existingResolved;
    // server-generated id for the session this request may still create
    private String reservedId;
    private String body;
    private static final Logger logger = Logger.getLogger(RequestBuilder.class.getName());
    private static final Cookie[] EMPTY_COOKIES = new Cookie[0];
    private static final String[] EMPTY_STRINGS = new String[0];
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    // DRBG locks per instance, so one per thread never contends. The default on Linux (NativePRNG)
    // shares one JVM-wide lock across all instances, which a per-thread copy would not avoid.
    private static final ThreadLocal<SecureRandom> RANDOM = ThreadLocal.withInitial(() -> {
        try {
            return SecureRandom.getInstance("DRBG");
        } catch (java.security.NoSuchAlgorithmException e) {
            return new SecureRandom();
        }
    });

    public RequestBuilder(FullHttpRequest request, boolean secure) {
        super(request);

        this.uri = request.uri();

        ByteBuf content = request.content();

        Set<io.netty.handler.codec.http.cookie.Cookie> _cookies;
        String value = request.headers().get(HttpHeaderNames.COOKIE);
        if (value == null) {
            _cookies = Collections.emptySet();
        } else {
            try {
                // Use LAX decoder to be more lenient with cookie parsing
                _cookies = ServerCookieDecoder.LAX.decode(value);
            } catch (Exception e) {
                logger.warning("Failed to parse cookies: " + value + ", error: " + e.getMessage());
                _cookies = Collections.emptySet();
            }
        }

        int i = _cookies.size();
        if (i == 0) {
            this.cookies = EMPTY_COOKIES;
        } else {
            this.cookies = new Cookie[i];
            for (io.netty.handler.codec.http.cookie.Cookie _cookie : _cookies) {
                if (_cookie.name().equalsIgnoreCase(JSESSIONID)) {
                    this.sessionId = _cookie.value();
                }
                Cookie cookie = new CookieImpl(_cookie.name());
                cookie.setValue(_cookie.value());
                cookie.setDomain(_cookie.domain());
                cookie.setHttpOnly(_cookie.isHttpOnly());
                cookie.setMaxAge(_cookie.maxAge());
                cookie.setPath(_cookie.path());
                cookie.setSecure(secure);
                cookies[--i] = cookie;
            }
        }

        if (content.isReadable()) {
            String originHeader = request.headers().get(HttpHeaderNames.CONTENT_TYPE);
            String contentType = originHeader;
            if (contentType != null) {
                int semi = contentType.indexOf(';');
                if (semi != -1) {
                    contentType = contentType.substring(0, semi);
                }
            }
            // A body without Content-Type is legal (RFC 9110 §8.3); treat it as opaque text
            // instead of failing the request.
            if (contentType == null) {
                contentType = "";
            }
            String normalizedContentType = contentType.trim().toLowerCase(Locale.ROOT);
            // Skip eager UTF-8 decoding for raw binary payloads; body() decodes lazily if called.
            if (!"application/octet-stream".equals(normalizedContentType)) {
                this.body = content.toString(CharsetUtil.UTF_8);
            }
            switch (normalizedContentType) {
                case "multipart/form-data":
                    String boundary = null;
                    int index;
                    if (originHeader != null && (index = originHeader.lastIndexOf("boundary=")) != -1) {
                        boundary = "--" + originHeader.substring(index + 9);
                        if (boundary.endsWith("\n")) {
                            //strip it off
                            boundary = boundary.substring(0, boundary.length() - 1);
                        }
                        this.body = this.body.substring(0, this.body.indexOf(boundary) + boundary.length());
                    }

                    if (boundary != null && !this.body.startsWith(boundary)) {
                        parseQuery(this.body, false);
                    }

                    // TODO
                    final HttpDataFactory factory = new DefaultHttpDataFactory(DefaultHttpDataFactory.MINSIZE); // Disk if size exceed
                    HttpPostRequestDecoder decoder = new HttpPostRequestDecoder(factory, request);
                    InterfaceHttpData fileData;
                    List<FileEntity> list = new ArrayList<>();
                    while (decoder.hasNext()) {
                        fileData = decoder.next();
                        if (fileData != null && fileData.getHttpDataType() == InterfaceHttpData.HttpDataType.FileUpload) {
                            MixedFileUpload upload = (MixedFileUpload) fileData;
                            Attachment attachment = new Attachment();
                            attachment.setContentType(upload.getContentType().trim());
                            attachment.setFilename(upload.getFilename().trim());
                            attachment.setContentTransferEncoding(upload.getContentTransferEncoding().trim());
                            try {
                                attachment.setContent(upload.get());
                            } catch (IOException e) {
                                logger.log(Level.SEVERE, e.getMessage(), e);
                            }

                            list.add(attachment);
                        }
                    }
                    this.attachments = list;
                    break;

                case "":
                case "text/plain":
                case "application/json":
                case "application/octet-stream":
                    break;
                case "application/x-www-form-urlencoded":
                default:
                    parseQuery(content.toString(CharsetUtil.UTF_8), false);
                    break;
            }
        }

        // Fast-path plain URIs without query strings or percent-encoding (e.g. /baseline11, /json/10)
        // to avoid allocating QueryStringDecoder and parameter maps on every request.
        if (this.uri != null && this.uri.indexOf('?') < 0 && this.uri.indexOf('%') < 0) {
            this.path = this.uri;
            this.query = this.uri.isEmpty() ? null : "";
        } else {
            QueryStringDecoder q = parseQuery(request.uri(), true);
            this.path = q.path();
            if (!this.path.isEmpty()) {
                List<String> qValues = q.parameters().get("q");
                if (qValues != null && !qValues.isEmpty()) {
                    query = qValues.get(0);
                } else {
                    query = "";
                }
            }
        }
        this.secure = secure;
    }

    public RequestBuilder(FullHttpRequest request) {
        this(request, false);
    }

    @Override
    public List<FileEntity> getAttachments() {
        return this.attachments != null ? this.attachments : null;
    }

    private QueryStringDecoder parseQuery(String uri, boolean hasPath) {
        QueryStringDecoder decoder = new QueryStringDecoder(uri, hasPath);
        Map<String, List<String>> parameters = decoder.parameters();
        Iterator<Map.Entry<String, List<String>>> iterator = parameters.entrySet().iterator();
        Map.Entry<String, List<String>> element;
        while (iterator.hasNext()) {
            element = iterator.next();
            this.setParameter(element.getKey(), element.getValue());
        }

        return decoder;
    }

    private void setParameter(String name, List<String> values) {
        if (this.params == null) {
            this.params = new HashMap<>(4);
        }
        this.params.put(name, values);
    }

    public boolean hasParameters() {
        return this.params != null && !this.params.isEmpty();
    }

    /**
     * Direct O(1) lookup against Netty's {@link HttpHeaders} without materializing {@link Headers}.
     */
    public String header(CharSequence name) {
        return this.request != null ? this.request.headers().get(name) : null;
    }

    public Session getSession(String id) {
        Session s = manager.getSession(id);
        if (s != null) {
            this.existingResolved = true;
            this.session = s;
        }
        return s;
    }

    public Session getSession(String id, boolean generated) {
        Session s = manager.getSession(id, generated);
        if (s != null) {
            this.existingResolved = true;
            this.session = s;
        }
        return s;
    }

    /**
     * Returns the id of this request's session without creating the session: the id of the
     * client's existing session, or else a new server-generated id reserved for this request.
     * If an action later calls {@link #getSession()}, the session is created under this id.
     *
     * @return the session id this request uses
     */
    public String sessionId() {
        resolveExisting();
        if (session != null) {
            return session.getId();
        }
        if (reservedId == null) {
            reservedId = newSessionId();
        }
        return reservedId;
    }

    /**
     * Tells whether this request has a server-side session: one the client sent a valid cookie
     * for, or one created while handling the request. Only then is a session cookie sent back.
     *
     * @return true if a session exists for this request
     */
    public boolean hasSession() {
        resolveExisting();
        return session != null;
    }

    /**
     * Returns the session for this request, creating it on first use. A client-supplied
     * {@code JSESSIONID} is honored only if it is well formed and already exists on the server;
     * otherwise a new server-generated identifier is used, so a client can never choose its own
     * session id (session fixation). A request that never calls this creates no session.
     */
    @Override
    public Session getSession() {
        resolveExisting();
        if (session == null) {
            session = manager.getSession(sessionId(), true);
        }
        return session;
    }

    /**
     * Replaces the current session id with a new one, keeping the session attributes. The
     * request handler sends the new {@code JSESSIONID} cookie with the response. Call it on
     * privilege change, for example after login.
     */
    @Override
    public Session regenerateSession() {
        Session current = getSession();
        session = manager.regenerateSession(current.getId());
        return session;
    }

    private void resolveExisting() {
        if (!existingResolved) {
            existingResolved = true;
            if (SessionManager.isValidSessionId(sessionId)) {
                session = manager.getSession(sessionId, false);
            }
        }
    }

    /**
     * A new session id in the same format as {@link SessionManager#newSessionId()} (32 uppercase
     * hex characters, 128 random bits). Every request reserves one, so it is drawn from a
     * per-thread {@link SecureRandom} rather than the single shared one behind
     * {@code UUID.randomUUID()}, which event-loop threads would otherwise queue on.
     */
    static String newSessionId() {
        byte[] bytes = new byte[16];
        RANDOM.get().nextBytes(bytes);
        char[] out = new char[32];
        for (int i = 0; i < 16; i++) {
            out[i * 2] = HEX[(bytes[i] >> 4) & 0xF];
            out[i * 2 + 1] = HEX[bytes[i] & 0xF];
        }
        return new String(out);
    }

    @Override
    public String query() {
        return this.query;
    }

    public String path() {
        return this.path;
    }

    /**
     * @return body string.
     */
    @Override
    public String body() {
        if (this.body == null && this.request != null) {
            ByteBuf content = this.request.content();
            if (content != null && content.isReadable()) {
                this.body = content.toString(CharsetUtil.UTF_8);
            }
        }
        return this.body;
    }

    /**
     * Returns the raw request payload bytes without UTF-8 decoding or advancing the underlying
     * {@link ByteBuf} reader index.
     */
    public byte[] rawBody() {
        if (this.request == null) {
            return EMPTY_BYTES;
        }
        ByteBuf content = this.request.content();
        if (content == null) {
            return EMPTY_BYTES;
        }
        int len = content.readableBytes();
        if (len == 0) {
            return EMPTY_BYTES;
        }
        byte[] out = new byte[len];
        content.getBytes(content.readerIndex(), out);
        return out;
    }

    @Override
    public boolean isSecure() {
        return this.secure;
    }

    /**
     * Returns the request body as an {@link InputStream}, like the other tinystruct servers do.
     * Each call returns a new stream starting at the beginning of the body; reading it does not
     * affect {@link #body()} or {@link #rawBody()}. Valid while the request is being handled.
     */
    @Override
    public InputStream stream() {
        ByteBuf content = this.request != null ? this.request.content() : null;
        if (content == null) {
            return InputStream.nullInputStream();
        }
        return new BodyInputStream(content.duplicate());
    }

    /** Reads a body buffer; {@link #readAllBytes()} copies it in one step. */
    private static final class BodyInputStream extends ByteBufInputStream {
        private final ByteBuf buffer;

        BodyInputStream(ByteBuf buffer) {
            super(buffer);
            this.buffer = buffer;
        }

        @Override
        public byte[] readAllBytes() {
            int len = this.buffer.readableBytes();
            if (len == 0) {
                return EMPTY_BYTES;
            }
            byte[] out = new byte[len];
            this.buffer.readBytes(out);
            return out;
        }
    }

    /**
     * @return Parameter Names
     */
    @Override
    public String[] parameterNames() {
        return (this.params == null || this.params.isEmpty())
                ? EMPTY_STRINGS
                : this.params.keySet().toArray(EMPTY_STRINGS);
    }

    @Override
    public Version version() {
        return this.version;
    }

    @Override
    public void setVersion(Version version) {
        this.version = version;
    }

    @Override
    public Headers headers() {
        if (this.headers == null) {
            this.headers = new Headers();
            if (this.request != null) {
                HttpHeaders nettyHeaders = this.request.headers();
                nettyHeaders.forEach(h -> this.headers.add(Header.value0f(h.getKey()).set(h.getValue())));
            }
        }
        return this.headers;
    }

    @Override
    public Method method() {
        if (this.method == null) {
            this.method = Method.valueOf(this.request.method().name());
        }
        return this.method;
    }

    @Override
    public Request<FullHttpRequest, InputStream> setMethod(Method method) {
        this.method = method;
        return this;
    }

    @Override
    public String uri() {
        return this.uri;
    }

    @Override
    public Request<FullHttpRequest, InputStream> setUri(String uri) {
        this.uri = uri;
        return this;
    }

    @Override
    public String getParameter(String name) {
        if (this.params != null) {
            List<String> values = this.params.get(name);
            if (values != null && !values.isEmpty()) {
                return values.get(0);
            }
        }
        return null;
    }

    @Override
    public Cookie[] cookies() {
        return cookies;
    }
}
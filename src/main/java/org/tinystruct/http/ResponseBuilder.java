package org.tinystruct.http;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.util.concurrent.EventExecutor;
import org.tinystruct.ApplicationException;

import java.nio.ByteBuffer;

public class ResponseBuilder extends ResponseWrapper<FullHttpResponse, FullHttpResponse> {
    private ResponseStatus status;
    private Version version;
    private Headers headers;
    private final ChannelHandlerContext ctx; // Netty context for immediate flush

    public ResponseBuilder(FullHttpResponse response, ChannelHandlerContext ctx) {
        super(response);
        this.ctx = ctx;
        this.status = ResponseStatus.valueOf(response.status().code());
    }

    public void setContentType(String contentType) {
        this.response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        if (this.headers != null) {
            this.headers.add(Header.CONTENT_TYPE.set(contentType));
        }
    }

    /**
     * Adds a response header using a single Netty header lookup (deduplicating case-insensitively)
     * and substituting the cached {@link HttpHeaderNames#CONTENT_TYPE} {@code AsciiString} for the
     * most frequent header name.
     */
    @Override
    public void addHeader(String header, Object value) {
        CharSequence name = "Content-Type".equals(header) ? HttpHeaderNames.CONTENT_TYPE : header;
        HttpHeaders nettyHeaders = this.response.headers();
        String existing = nettyHeaders.get(name);
        if (existing == null) {
            if (this.headers != null) {
                this.headers.add(new Header(header).set(value));
            }
            if (value instanceof Integer) {
                nettyHeaders.addInt(name, (Integer) value);
            } else {
                nettyHeaders.add(name, value);
            }
        } else if (!existing.equalsIgnoreCase(value.toString())) {
            if (value instanceof Integer) {
                nettyHeaders.addInt(name, (Integer) value);
            } else {
                nettyHeaders.add(name, value);
            }
        }
    }

    @Override
    public void addCookie(Cookie cookie) {
        addHeader(Header.SET_COOKIE.name(), cookie.toString());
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
    public ResponseStatus status() {
        return this.status;
    }

    @Override
    public Response<FullHttpResponse, FullHttpResponse> setStatus(ResponseStatus status) {
        this.status = status;
        this.response.setStatus(HttpResponseStatus.valueOf(status.code()));
        return this;
    }

    @Override
    public Headers headers() {
        if (this.headers == null) {
            this.headers = new Headers();
            HttpHeaders nettyHeaders = this.response.headers();
            for (String name : nettyHeaders.names()) {
                this.headers.add(Header.value0f(name).set(nettyHeaders.get(name)));
            }
        }
        return this.headers;
    }

    @Override
    public FullHttpResponse get() {
        return this.response;
    }

    /**
     * Returns the Netty {@link EventExecutor} (event loop) bound to this response's channel, or
     * {@code null} when no channel context is attached. Actions can schedule non-blocking delayed
     * work on this executor and return a {@link java.util.concurrent.CompletionStage} to avoid
     * blocking a thread or hopping across thread pools.
     */
    public EventExecutor executor() {
        return this.ctx != null ? this.ctx.executor() : null;
    }

    @Override
    public void sendRedirect(String url) throws ApplicationException {
        this.response.content().clear();

        ResponseHeaders responseHeaders = new ResponseHeaders(this);
        responseHeaders.add(Header.CONTENT_LENGTH.setInt(0));
        responseHeaders.add(Header.LOCATION.set(url));
        this.setStatus(ResponseStatus.TEMPORARY_REDIRECT);
    }

    /**
     * Write and flush bytes immediately to the client using Netty's channel.
     * This is critical for SSE streaming.
     */
    @Override
    public void writeAndFlush(byte[] bytes) throws ApplicationException {
        // Netty: Write as a new chunk and flush immediately for SSE
        ctx.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(bytes)));
    }

    /**
     * Write and flush the remaining bytes from the given {@link ByteBuffer} immediately
     * using Netty's zero-copy {@link Unpooled#wrappedBuffer(ByteBuffer)}.
     *
     * <p>For direct {@link ByteBuffer}s, Netty writes native memory directly to the channel
     * without copying into a heap {@code byte[]}. The buffer's position is advanced to its limit.</p>
     */
    @Override
    public void writeAndFlush(ByteBuffer buffer) throws ApplicationException {
        if (buffer == null || !buffer.hasRemaining()) {
            ctx.writeAndFlush(new DefaultHttpContent(Unpooled.EMPTY_BUFFER));
            return;
        }
        ByteBuf wrapped = Unpooled.wrappedBuffer(buffer);
        buffer.position(buffer.limit());
        ctx.writeAndFlush(new DefaultHttpContent(wrapped));
    }

    @Override
    public void close() throws ApplicationException {
        ctx.close();
    }
}
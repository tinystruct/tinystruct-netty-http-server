package org.tinystruct.http;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class ResponseBuilderByteBufferTest {

    private static ChannelHandlerContext contextOf(EmbeddedChannel channel) {
        return channel.pipeline().context("anchor");
    }

    private static EmbeddedChannel newChannel() {
        return new EmbeddedChannel(new ChannelInboundHandlerAdapter() {});
    }

    @Test
    void writeAndFlushDirectByteBufferIsZeroCopy() throws Exception {
        byte[] payload = "direct-zero-copy-payload".getBytes(StandardCharsets.UTF_8);
        ByteBuffer direct = ByteBuffer.allocateDirect(payload.length);
        direct.put(payload);
        direct.flip();

        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("anchor", new ChannelInboundHandlerAdapter());
        FullHttpResponse nettyResp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        ResponseBuilder builder = new ResponseBuilder(nettyResp, contextOf(channel));

        try {
            builder.writeAndFlush(direct);

            assertFalse(direct.hasRemaining());
            DefaultHttpContent chunk = assertInstanceOf(DefaultHttpContent.class, channel.readOutbound());
            ByteBuf buf = chunk.content();
            try {
                assertTrue(buf.isDirect(), "Direct ByteBuffer should remain direct (zero-copy)");
                assertEquals("direct-zero-copy-payload", buf.toString(StandardCharsets.UTF_8));
            } finally {
                chunk.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void writeAndFlushSlicedHeapByteBufferSharesBackingArray() throws Exception {
        byte[] backing = "prefix-zero-copy-suffix".getBytes(StandardCharsets.UTF_8);
        ByteBuffer slice = ByteBuffer.wrap(backing, 7, 9).slice();

        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("anchor", new ChannelInboundHandlerAdapter());
        FullHttpResponse nettyResp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        ResponseBuilder builder = new ResponseBuilder(nettyResp, contextOf(channel));

        try {
            builder.writeAndFlush(slice);

            assertFalse(slice.hasRemaining());
            DefaultHttpContent chunk = assertInstanceOf(DefaultHttpContent.class, channel.readOutbound());
            ByteBuf buf = chunk.content();
            try {
                assertTrue(buf.hasArray());
                assertSame(backing, buf.array(), "Heap ByteBuffer should share backing array without copying");
                assertEquals("zero-copy", buf.toString(StandardCharsets.UTF_8));
            } finally {
                chunk.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void writeAndFlushReadOnlyByteBuffer() throws Exception {
        byte[] payload = "read-only-netty".getBytes(StandardCharsets.UTF_8);
        ByteBuffer readOnly = ByteBuffer.wrap(payload).asReadOnlyBuffer();

        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("anchor", new ChannelInboundHandlerAdapter());
        FullHttpResponse nettyResp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        ResponseBuilder builder = new ResponseBuilder(nettyResp, contextOf(channel));

        try {
            builder.writeAndFlush(readOnly);

            assertFalse(readOnly.hasRemaining());
            DefaultHttpContent chunk = assertInstanceOf(DefaultHttpContent.class, channel.readOutbound());
            try {
                assertEquals("read-only-netty", chunk.content().toString(StandardCharsets.UTF_8));
            } finally {
                chunk.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void writeAndFlushNullAndEmptyBuffersEmitEmptyContent() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("anchor", new ChannelInboundHandlerAdapter());
        FullHttpResponse nettyResp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        ResponseBuilder builder = new ResponseBuilder(nettyResp, contextOf(channel));

        try {
            builder.writeAndFlush((ByteBuffer) null);
            builder.writeAndFlush(ByteBuffer.allocate(0));

            for (int i = 0; i < 2; i++) {
                DefaultHttpContent chunk = assertInstanceOf(DefaultHttpContent.class, channel.readOutbound());
                assertSame(Unpooled.EMPTY_BUFFER, chunk.content());
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}

package com.agent.app.router;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;

/**
 * The one way a JSON body or an event-stream frame leaves a handler.
 *
 * A body that could not be built is a server error, never the status the caller asked for: answering
 * 200 with a body that says something went wrong tells a client both things at once. The mapper is
 * held here rather than in each handler so a test can hand in one that fails and prove the answer is
 * a 500.
 */
public final class JsonResponses {

    private static final String SERVER_ERROR_BODY = "{\"error\":\"Internal server error\"}";

    private final ObjectMapper mapper;

    public JsonResponses(ObjectMapper mapper) {
        this.mapper = mapper != null ? mapper : new ObjectMapper();
    }

    /** A body for the status asked for, or a 500 when it cannot be serialized. */
    public void sendBody(ChannelHandlerContext ctx, HttpResponseStatus status, ObjectNode body, boolean keepAlive) {
        sendBody(ctx, status, body, keepAlive, null);
    }

    /** The same, for an answer that also tells the caller when to come back. */
    public void sendBody(
            ChannelHandlerContext ctx,
            HttpResponseStatus status,
            ObjectNode body,
            boolean keepAlive,
            Integer retryAfterSeconds
    ) {
        String json = json(body);
        if (json == null) {
            write(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, SERVER_ERROR_BODY, false, null);
            return;
        }
        write(ctx, status, json, keepAlive, retryAfterSeconds);
    }

    /**
     * One server-sent event. False when the frame could not be built, so the caller can end the
     * stream instead of writing a frame a client would read as a value.
     */
    public boolean sendSse(ChannelHandlerContext ctx, String eventName, ObjectNode body) {
        return sendSse(ctx, null, eventName, body);
    }

    public boolean sendSse(ChannelHandlerContext ctx, String id, String eventName, ObjectNode body) {
        String json = json(body);
        if (json == null) {
            return false;
        }
        StringBuilder frame = new StringBuilder();
        if (id != null && !id.isBlank()) {
            frame.append("id: ").append(id).append('\n');
        }
        frame.append("event: ").append(eventName).append("\ndata: ").append(json).append("\n\n");
        ctx.writeAndFlush(new DefaultHttpContent(Unpooled.copiedBuffer(frame.toString(), CharsetUtil.UTF_8)));
        return true;
    }

    /** The serialized body, or null when this mapper could not write it. */
    private String json(ObjectNode body) {
        if (body == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(body);
        } catch (Exception e) {
            System.err.println("Could not serialize a response body: " + e.getMessage());
            return null;
        }
    }

    private void write(
            ChannelHandlerContext ctx,
            HttpResponseStatus status,
            String body,
            boolean keepAlive,
            Integer retryAfterSeconds
    ) {
        byte[] bytes = body.getBytes(CharsetUtil.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                status,
                Unpooled.wrappedBuffer(bytes)
        );
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpHeaderValues.APPLICATION_JSON);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
        if (retryAfterSeconds != null) {
            response.headers().setInt(HttpHeaderNames.RETRY_AFTER, retryAfterSeconds);
        }

        if (keepAlive) {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            ctx.writeAndFlush(response);
        } else {
            ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        }
    }
}

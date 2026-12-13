package com.agent.app.auth;

import com.agent.app.auth.AuthVerifier.AuthException;
import com.agent.app.auth.AuthVerifier.AuthPrincipal;
import com.agent.app.router.RouteHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.AttributeKey;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;

import java.util.Objects;

public final class AuthFilter {

    public static final AttributeKey<AuthPrincipal> PRINCIPAL_ATTR =
            AttributeKey.valueOf("agenthandler.auth.principal");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AuthFilter() {}

    public static RouteHandler requireAuth(AuthVerifier verifier, RouteHandler next) {
        Objects.requireNonNull(verifier, "verifier must not be null");
        Objects.requireNonNull(next, "next must not be null");

        return (ctx, req) -> {
            boolean keepAlive = HttpUtil.isKeepAlive(req);
            String authHeader = req.headers().get(HttpHeaderNames.AUTHORIZATION);
            req.retain();

            verifier.verifyAsync(authHeader).whenComplete((principal, err) ->
                    ctx.executor().execute(() -> {
                        try {
                            if (!ctx.channel().isActive()) {
                                return;
                            }
                            if (err != null) {
                                Throwable cause = err.getCause() != null ? err.getCause() : err;
                                HttpResponseStatus status = HttpResponseStatus.SERVICE_UNAVAILABLE;
                                String message = "Authentication service unavailable";
                                if (cause instanceof AuthException authEx) {
                                    status = HttpResponseStatus.valueOf(authEx.statusCode());
                                    message = authEx.getMessage();
                                }
                                sendError(ctx, status, message, keepAlive);
                                return;
                            }
                            ctx.channel().attr(PRINCIPAL_ATTR).set(principal);
                            next.handle(ctx, req);
                        } catch (Exception e) {
                            sendError(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, "Internal server error", false);
                        } finally {
                            ReferenceCountUtil.release(req);
                        }
                    })
            );
        };
    }

    private static void sendError(ChannelHandlerContext ctx, HttpResponseStatus status, String message, boolean keepAlive) {
        String json;
        try {
            json = MAPPER.writeValueAsString(MAPPER.createObjectNode().put("error", message != null ? message : "Unauthorized"));
        } catch (Exception e) {
            json = "{\"error\":\"Unauthorized\"}";
        }
        byte[] bytes = json.getBytes(CharsetUtil.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                status,
                Unpooled.wrappedBuffer(bytes)
        );
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpHeaderValues.APPLICATION_JSON);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);

        if (keepAlive) {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            ctx.writeAndFlush(response);
        } else {
            ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        }
    }
}

package com.agent.app.handlers;

import com.agent.app.router.RouteHandler;
import com.agent.app.services.LLMService;
import com.fasterxml.jackson.databind.JsonNode;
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
import io.netty.util.CharsetUtil;

public class OpenaiHandler implements RouteHandler {

    private final LLMService llmService;
    private final ObjectMapper mapper = new ObjectMapper();

    public OpenaiHandler(LLMService llmService) {
        this.llmService = llmService;
    }

    @Override
    public void handle(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        String rawBody = req.content().toString(CharsetUtil.UTF_8);
        String prompt;
        
        try {
            JsonNode json = mapper.readTree(rawBody);
            prompt = json.path("prompt").asText("");
        } catch (Exception e) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson("Invalid JSON body"), keepAlive);
            return;
        }

        if (prompt.isBlank()) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson("Missing 'prompt' field"), keepAlive);
            return;
        }

        llmService.generateAsync(prompt).whenComplete((reply, err) ->
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        HttpResponseStatus status = (cause instanceof IllegalArgumentException)
                                ? HttpResponseStatus.BAD_REQUEST
                                : HttpResponseStatus.INTERNAL_SERVER_ERROR;
                        sendJson(ctx, status, errorJson(cause.getMessage()), keepAlive);
                        return;
                    }
                    sendJson(ctx, HttpResponseStatus.OK, responseJson(reply), keepAlive);
                })
        );
    }

    private String responseJson(String reply) {
        try {
            return mapper.writeValueAsString(mapper.createObjectNode().put("response", reply));
        } catch (Exception e) {
            return "{\"error\":\"Failed to serialize response\"}";
        }
    }

    private String errorJson(String message) {
        try {
            return mapper.writeValueAsString(mapper.createObjectNode().put("error", message != null ? message : "Unknown error"));
        } catch (Exception e) {
            return "{\"error\":\"Unknown error\"}";
        }
    }

    private void sendJson(ChannelHandlerContext ctx, HttpResponseStatus status, String body, boolean keepAlive) {
        byte[] bytes = body.getBytes(CharsetUtil.UTF_8);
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

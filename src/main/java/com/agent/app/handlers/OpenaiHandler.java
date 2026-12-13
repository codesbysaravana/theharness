package com.agent.app.handlers;

import com.agent.app.auth.AuthFilter;
import com.agent.app.auth.AuthVerifier.AuthPrincipal;
import com.agent.app.router.RouteHandler;
import com.agent.app.runs.RunRecord;
import com.agent.app.services.LLMService;
import com.agent.app.services.LLMService.RunResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public class OpenaiHandler implements RouteHandler {

    private final LLMService llmService;
    private final ObjectMapper mapper = new ObjectMapper();

    public OpenaiHandler(LLMService llmService) {
        this.llmService = llmService;
    }

    @Override
    public void handle(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        JsonNode json = parseJsonBody(ctx, req, keepAlive);
        if (json == null) {
            return;
        }

        String prompt = json.path("prompt").asText("");
        if (prompt.isBlank()) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson(null, "Missing 'prompt' field"), keepAlive);
            return;
        }

        String runId = UUID.randomUUID().toString();
        AuthPrincipal principal = ctx.channel().attr(AuthFilter.PRINCIPAL_ATTR).get();
        String userId = principal != null ? principal.userId() : null;
        completeRunAsync(ctx, keepAlive, runId, llmService.startAsync(runId, prompt, userId));
    }

    public void resume(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        JsonNode json = parseJsonBody(ctx, req, keepAlive);
        if (json == null) {
            return;
        }

        String runId = json.path("run_id").asText("");
        if (runId.isBlank()) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson(null, "Missing 'run_id' field"), keepAlive);
            return;
        }

        boolean retryRunning = json.path("retry_running").asBoolean(false);
        completeRunAsync(ctx, keepAlive, runId, llmService.resumeAsync(runId, retryRunning));
    }

    public void listRuns(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        llmService.listRunsAsync().whenComplete((runs, err) ->
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        sendJson(ctx, mapErrorStatus(cause), errorJson(null, cause.getMessage()), keepAlive);
                        return;
                    }
                    sendJson(ctx, HttpResponseStatus.OK, runsListJson(runs), keepAlive);
                })
        );
    }

    private JsonNode parseJsonBody(ChannelHandlerContext ctx, FullHttpRequest req, boolean keepAlive) {
        try {
            return mapper.readTree(req.content().toString(CharsetUtil.UTF_8));
        } catch (Exception e) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson(null, "Invalid JSON body"), keepAlive);
            return null;
        }
    }

    private void completeRunAsync(
            ChannelHandlerContext ctx,
            boolean keepAlive,
            String runId,
            CompletableFuture<RunResult> future
    ) {
        future.whenComplete((result, err) ->
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        HttpResponseStatus status = mapErrorStatus(cause);
                        sendJson(ctx, status, errorJson(runId, cause.getMessage()), keepAlive);
                        return;
                    }
                    sendJson(ctx, HttpResponseStatus.OK, runResultJson(result), keepAlive);
                })
        );
    }

    private HttpResponseStatus mapErrorStatus(Throwable cause) {
        if (cause instanceof IllegalArgumentException) {
            return HttpResponseStatus.BAD_REQUEST;
        }
        if (cause instanceof IllegalStateException) {
            return HttpResponseStatus.CONFLICT;
        }
        return HttpResponseStatus.INTERNAL_SERVER_ERROR;
    }

    private String runResultJson(RunResult result) {
        try {
            ObjectNode node = mapper.createObjectNode();
            node.put("run_id", result.runId());
            node.put("response", result.response());
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            return "{\"error\":\"Failed to serialize response\"}";
        }
    }

    private String runsListJson(List<RunRecord> runs) {
        try {
            ObjectNode root = mapper.createObjectNode();
            ArrayNode items = root.putArray("runs");
            for (RunRecord run : runs) {
                ObjectNode item = items.addObject();
                item.put("run_id", run.runId);
                if (run.userId != null) {
                    item.put("user_id", run.userId);
                }
                item.put("status", run.status != null ? run.status.name() : null);
                item.put("step", run.step);
                if (run.containerId != null) {
                    item.put("container_id", run.containerId);
                }
            }
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            return "{\"error\":\"Failed to serialize runs\"}";
        }
    }

    private String errorJson(String runId, String message) {
        try {
            ObjectNode node = mapper.createObjectNode();
            if (runId != null && !runId.isBlank()) {
                node.put("run_id", runId);
            }
            node.put("error", message != null ? message : "Unknown error");
            return mapper.writeValueAsString(node);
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

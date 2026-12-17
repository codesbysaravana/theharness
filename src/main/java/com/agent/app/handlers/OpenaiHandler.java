package com.agent.app.handlers;

import com.agent.app.auth.AuthFilter;
import com.agent.app.conversations.ConversationRecord;
import com.agent.app.auth.AuthVerifier.AuthPrincipal;
import com.agent.app.router.RouteHandler;
import com.agent.app.router.Router;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunRecord.ToolCall;
import com.agent.app.runs.RunRecord.ToolCallStatus;
import com.agent.app.runs.RunRecord.TraceEvent;
import com.agent.app.runs.RunStatus;
import com.agent.app.services.LLMService;
import com.agent.app.services.LLMService.RunCapacityException;
import com.agent.app.services.LLMService.RunResult;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.util.CharsetUtil;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class OpenaiHandler implements RouteHandler {

    private final LLMService llmService;
    private final ObjectMapper mapper;

    public OpenaiHandler(LLMService llmService) {
        this(llmService, new ObjectMapper());
    }

    /** The mapper is a seam: a test hands in one that fails, to prove a failure is not a 200. */
    OpenaiHandler(LLMService llmService, ObjectMapper mapper) {
        this.mapper = mapper != null ? mapper : new ObjectMapper();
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

        String requestedRunId = json.path("run_id").asText("");
        String runId;
        if (!requestedRunId.isBlank()) {
            try {
                runId = WorkspaceManager.validateRunId(requestedRunId.trim());
            } catch (IllegalArgumentException e) {
                sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson(null, e.getMessage()), keepAlive);
                return;
            }
            if (llmService.runExists(runId)) {
                sendJson(ctx, HttpResponseStatus.CONFLICT, errorJson(runId, "Run already exists: " + runId), keepAlive);
                return;
            }
        } else {
            runId = UUID.randomUUID().toString();
        }
        String requestedConversationId = json.path("conversation_id").asText("");
        String conversationId = null;
        if (!requestedConversationId.isBlank()) {
            try {
                conversationId = ConversationRecord.validateConversationId(requestedConversationId.trim());
            } catch (IllegalArgumentException e) {
                sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson(runId, e.getMessage()), keepAlive);
                return;
            }
        }

        String userId = callerUserId(ctx);
        boolean async = json.path("async").asBoolean(false);
        CompletableFuture<RunResult> future = conversationId == null
                ? llmService.startAsync(runId, prompt, userId)
                : llmService.startAsync(runId, prompt, userId, conversationId);

        if (async) {
            if (future.isCompletedExceptionally()) {
                completeRunAsync(ctx, keepAlive, runId, future);
                return;
            }
            sendBody(ctx, HttpResponseStatus.ACCEPTED, acceptedJson(runId), keepAlive);
            return;
        }
        completeRunAsync(ctx, keepAlive, runId, future);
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
        boolean async = json.path("async").asBoolean(false);
        String userId = callerUserId(ctx);

        if (!async) {
            completeRunAsync(ctx, keepAlive, runId, llmService.resumeAsync(runId, retryRunning, userId));
            return;
        }

        llmService.getRunAsync(runId, userId).whenComplete((record, err) ->
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        sendJson(ctx, mapErrorStatus(cause), errorJson(runId, cause.getMessage()), keepAlive);
                        return;
                    }
                    if (record.status == RunStatus.COMPLETED) {
                        sendBody(ctx, HttpResponseStatus.OK, runResultJson(new RunResult(record.runId, record.finalResponse)), keepAlive);
                        return;
                    }
                    if (!retryRunning && hasRunningTool(record)) {
                        sendJson(
                                ctx,
                                HttpResponseStatus.CONFLICT,
                                errorJson(runId, "Tool call was interrupted while RUNNING; resume with retry_running=true to re-execute"),
                                keepAlive
                        );
                        return;
                    }
                    CompletableFuture<RunResult> future = llmService.resumeAsync(runId, retryRunning, userId);
                    if (future.isCompletedExceptionally()) {
                        completeRunAsync(ctx, keepAlive, runId, future);
                        return;
                    }
                    sendBody(ctx, HttpResponseStatus.ACCEPTED, acceptedJson(runId), keepAlive);
                })
        );
    }

    public void listRuns(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        Integer limit;
        try {
            limit = parseLimitParam(req);
        } catch (IllegalArgumentException e) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson(null, e.getMessage()), keepAlive);
            return;
        }
        llmService.listRunsAsync(callerUserId(ctx), limit).whenComplete((runs, err) ->
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        sendJson(ctx, mapErrorStatus(cause), errorJson(null, cause.getMessage()), keepAlive);
                        return;
                    }
                    sendBody(ctx, HttpResponseStatus.OK, runsListJson(runs), keepAlive);
                })
        );
    }

    public void cancelRun(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        String runId = extractRunId(ctx, req);
        if (runId == null || runId.isBlank()) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson(null, "Missing run id"), keepAlive);
            return;
        }

        llmService.cancelRunAsync(runId, callerUserId(ctx)).whenComplete((record, err) ->
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        sendJson(ctx, mapErrorStatus(cause), errorJson(runId, cause.getMessage()), keepAlive);
                        return;
                    }
                    sendBody(ctx, HttpResponseStatus.OK, runDetailJson(record), keepAlive);
                })
        );
    }

    private static Integer parseLimitParam(FullHttpRequest req) {
        List<String> values = new QueryStringDecoder(req.uri()).parameters().get("limit");
        if (values == null || values.isEmpty()) {
            return null;
        }
        String raw = values.get(0);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid 'limit' query parameter: " + raw);
        }
        if (parsed < 1) {
            throw new IllegalArgumentException("'limit' must be at least 1");
        }
        return parsed;
    }

    public void getRun(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        String runId = extractRunId(ctx, req);
        if (runId == null || runId.isBlank()) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson(null, "Missing run id"), keepAlive);
            return;
        }

        llmService.getRunAsync(runId, callerUserId(ctx)).whenComplete((record, err) ->
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        sendJson(ctx, mapErrorStatus(cause), errorJson(runId, cause.getMessage()), keepAlive);
                        return;
                    }
                    sendBody(ctx, HttpResponseStatus.OK, runDetailJson(record), keepAlive);
                })
        );
    }

    public void streamRunEvents(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        String runId = extractRunId(ctx, req);
        if (runId == null || runId.isBlank()) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson(null, "Missing run id"), keepAlive);
            return;
        }

        String userId = callerUserId(ctx);
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<AutoCloseable> subscriptionRef = new AtomicReference<>();
        AtomicReference<AutoCloseable> deltaSubscriptionRef = new AtomicReference<>();
        // Nothing may go out before the response head. An update that arrives while the head is still
        // being written is held here and replayed the moment the head is out.
        AtomicBoolean headWritten = new AtomicBoolean(false);
        java.util.Queue<Runnable> beforeHead = new java.util.concurrent.ConcurrentLinkedQueue<>();

        AutoCloseable sub = llmService.subscribeRun(runId, snapshot ->
                ctx.executor().execute(() -> {
                    if (closed.get() || !ctx.channel().isActive()) {
                        return;
                    }
                    Runnable write = () -> {
                        boolean terminal = isTerminal(snapshot.status);
                        sendSseEvent(ctx, terminal ? "done" : "update", runDetailJson(snapshot));
                        if (terminal && closed.compareAndSet(false, true)) {
                            closeQuietly(subscriptionRef.get());
                            closeQuietly(deltaSubscriptionRef.get());
                            ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT)
                                    .addListener(ChannelFutureListener.CLOSE);
                        }
                    };
                    if (!headWritten.get()) {
                        beforeHead.add(write);
                        return;
                    }
                    write.run();
                })
        );
        subscriptionRef.set(sub);
        ctx.channel().closeFuture().addListener(f -> {
            closed.set(true);
            closeQuietly(subscriptionRef.get());
                        closeQuietly(deltaSubscriptionRef.get());
        });

        llmService.getRunAsync(runId, userId).whenComplete((record, err) ->
                ctx.executor().execute(() -> {
                    if (closed.get() || !ctx.channel().isActive()) {
                        closeQuietly(subscriptionRef.get());
                        closeQuietly(deltaSubscriptionRef.get());
                        return;
                    }
                    if (err != null) {
                        closed.set(true);
                        closeQuietly(subscriptionRef.get());
                        closeQuietly(deltaSubscriptionRef.get());
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        sendJson(ctx, mapErrorStatus(cause), errorJson(runId, cause.getMessage()), keepAlive);
                        return;
                    }

                    HttpResponse headers = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
                    headers.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream; charset=UTF-8");
                    headers.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-cache");
                    headers.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
                    headers.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
                    ctx.writeAndFlush(headers);

                    boolean terminal = isTerminal(record.status);
                    sendSseEvent(ctx, terminal ? "done" : "snapshot", runDetailJson(record));
                    headWritten.set(true);
                    for (Runnable queued = beforeHead.poll(); queued != null; queued = beforeHead.poll()) {
                        queued.run();
                    }
                    if (!terminal) {
                        // Model output as it streams. Subscribed after the headers and snapshot so a
                        // delta never arrives before them; what the current call has produced so far
                        // is replayed first.
                        deltaSubscriptionRef.set(llmService.subscribeDeltas(runId, (kind, text) ->
                                ctx.executor().execute(() -> {
                                    if (closed.get() || !ctx.channel().isActive()) {
                                        return;
                                    }
                                    ObjectNode delta = mapper.createObjectNode();
                                    delta.put("kind", kind);
                                    delta.put("text", text);
                                    sendSseEvent(ctx, "delta", delta.toString());
                                })));
                    }
                    if (terminal && closed.compareAndSet(false, true)) {
                        closeQuietly(subscriptionRef.get());
                        closeQuietly(deltaSubscriptionRef.get());
                        ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT).addListener(ChannelFutureListener.CLOSE);
                    }
                })
        );
    }

    private static boolean hasRunningTool(RunRecord record) {
        if (record.currentToolCalls == null) {
            return false;
        }
        for (ToolCall tc : record.currentToolCalls) {
            if (tc.status() == ToolCallStatus.RUNNING) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTerminal(RunStatus status) {
        return status == RunStatus.COMPLETED
                || status == RunStatus.FAILED
                || status == RunStatus.INTERRUPTED
                || status == RunStatus.CANCELLED;
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void sendSseEvent(ChannelHandlerContext ctx, String eventName, String jsonData) {
        String frame = "event: " + eventName + "\ndata: " + jsonData + "\n\n";
        ctx.writeAndFlush(new DefaultHttpContent(Unpooled.copiedBuffer(frame, CharsetUtil.UTF_8)));
    }

    private String extractRunId(ChannelHandlerContext ctx, FullHttpRequest req) {
        String runId = Router.pathParam(ctx, "id");
        if (runId != null && !runId.isBlank()) {
            return runId;
        }
        String path = new QueryStringDecoder(req.uri()).path();
        if (path.startsWith("/runs/")) {
            String tail = path.substring("/runs/".length());
            int slash = tail.indexOf('/');
            return slash >= 0 ? tail.substring(0, slash) : tail;
        }
        return null;
    }

    private String callerUserId(ChannelHandlerContext ctx) {
        AuthPrincipal principal = ctx.channel().attr(AuthFilter.PRINCIPAL_ATTR).get();
        return principal != null ? principal.userId() : null;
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
                        Integer retryAfter = cause instanceof RunCapacityException capacityEx
                                ? capacityEx.retryAfterSeconds()
                                : null;
                        sendJson(ctx, status, errorJson(runId, cause.getMessage()), keepAlive, retryAfter);
                        return;
                    }
                    sendBody(ctx, HttpResponseStatus.OK, runResultJson(result), keepAlive);
                })
        );
    }

    private HttpResponseStatus mapErrorStatus(Throwable cause) {
        if (cause instanceof RunCapacityException) {
            return HttpResponseStatus.TOO_MANY_REQUESTS;
        }
        if (cause instanceof IllegalArgumentException) {
            return HttpResponseStatus.BAD_REQUEST;
        }
        if (cause instanceof SecurityException) {
            return HttpResponseStatus.FORBIDDEN;
        }
        if (cause instanceof NoSuchElementException) {
            return HttpResponseStatus.NOT_FOUND;
        }
        if (cause instanceof IllegalStateException || cause instanceof CancellationException) {
            return HttpResponseStatus.CONFLICT;
        }
        return HttpResponseStatus.INTERNAL_SERVER_ERROR;
    }

    private String acceptedJson(String runId) {
        try {
            ObjectNode node = mapper.createObjectNode();
            node.put("run_id", runId);
            node.put("status", RunStatus.IN_PROGRESS.name());
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            return null;
        }
    }

    private String runResultJson(RunResult result) {
        try {
            ObjectNode node = mapper.createObjectNode();
            node.put("run_id", result.runId());
            node.put("response", result.response());
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            return null;
        }
    }

    private String runsListJson(List<RunRecord> runs) {
        try {
            ObjectNode root = mapper.createObjectNode();
            ArrayNode items = root.putArray("runs");
            for (RunRecord run : runs) {
                ObjectNode item = items.addObject();
                putRunSummaryFields(item, run);
            }
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            return null;
        }
    }

    private String runDetailJson(RunRecord run) {
        try {
            ObjectNode node = mapper.createObjectNode();
            putRunSummaryFields(node, run);
            putTimingFields(node, run);
            if (run.lastResponseId != null) {
                node.put("last_response_id", run.lastResponseId);
            }
            if (run.finalResponse != null) {
                node.put("final_response", run.finalResponse);
            }
            ArrayNode calls = node.putArray("current_tool_calls");
            if (run.currentToolCalls != null) {
                for (ToolCall tc : run.currentToolCalls) {
                    ObjectNode callNode = calls.addObject();
                    callNode.put("call_id", tc.callId());
                    callNode.put("name", tc.name());
                    callNode.put("arguments", tc.arguments());
                    callNode.put("status", tc.status() != null ? tc.status().name() : null);
                    if (tc.output() != null) {
                        callNode.put("output", tc.output());
                    }
                }
            }
            ArrayNode eventsNode = node.putArray("events");
            if (run.events != null) {
                for (TraceEvent ev : run.events) {
                    ObjectNode evNode = eventsNode.addObject();
                    evNode.put("id", ev.id());
                    evNode.put("ts", ev.ts());
                    evNode.put("kind", ev.kind());
                    evNode.put("depth", ev.depth());
                    evNode.put("label", ev.label());
                    if (ev.meta() != null) {
                        evNode.put("meta", ev.meta());
                    }
                    if (ev.detail() != null) {
                        ArrayNode detailArr = evNode.putArray("detail");
                        for (List<String> pair : ev.detail()) {
                            ArrayNode row = detailArr.addArray();
                            for (String cell : pair) {
                                row.add(cell);
                            }
                        }
                    }
                    if (ev.latencyMs() != null) {
                        evNode.put("latency_ms", ev.latencyMs());
                    }
                    if (ev.tokensIn() != null) {
                        evNode.put("tokens_in", ev.tokensIn());
                    }
                    if (ev.tokensOut() != null) {
                        evNode.put("tokens_out", ev.tokensOut());
                    }
                    if (ev.costUsd() != null) {
                        evNode.put("cost_usd", ev.costUsd());
                    }
                    if (ev.status() != null) {
                        evNode.put("status", ev.status().name());
                    }
                    if (ev.error() != null) {
                        evNode.put("error", ev.error());
                    }
                }
            }
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The run's own timeline in epoch millis, plus the gaps worth reading directly. Startup is the gap
     * from admission to a sandbox ready for its first command, which is the window the README defines;
     * a run that never called a tool has no sandbox, so it has no startup figure.
     */
    private void putTimingFields(ObjectNode node, RunRecord run) {
        if (run.admittedAt > 0L) {
            node.put("admitted_at", run.admittedAt);
        }
        if (run.firstModelCallAt > 0L) {
            node.put("first_model_call_at", run.firstModelCallAt);
        }
        if (run.firstToolCallAt > 0L) {
            node.put("first_tool_call_at", run.firstToolCallAt);
        }
        if (run.sandboxReadyAt > 0L) {
            node.put("sandbox_ready_at", run.sandboxReadyAt);
        }
        if (run.queueWaitMs > 0L) {
            node.put("queue_wait_ms", run.queueWaitMs);
        }
        if (run.sandboxWaitMs > 0L) {
            node.put("sandbox_wait_ms", run.sandboxWaitMs);
        }
        if (run.admittedAt > 0L && run.sandboxReadyAt >= run.admittedAt) {
            node.put("startup_ms", run.sandboxReadyAt - run.admittedAt);
        }
        if (run.admittedAt > 0L && run.firstModelCallAt >= run.admittedAt) {
            node.put("time_to_first_model_call_ms", run.firstModelCallAt - run.admittedAt);
        }
        if (run.admittedAt > 0L && run.firstToolCallAt >= run.admittedAt) {
            node.put("time_to_first_tool_call_ms", run.firstToolCallAt - run.admittedAt);
        }
        if (run.admittedAt > 0L && run.endedAt != null && run.endedAt >= run.admittedAt) {
            node.put("total_ms", run.endedAt - run.admittedAt);
        }
    }

    private void putRunSummaryFields(ObjectNode node, RunRecord run) {
        node.put("run_id", run.runId);
        if (run.userId != null) {
            node.put("user_id", run.userId);
        }
        if (run.conversationId != null) {
            node.put("conversation_id", run.conversationId);
        }
        if (run.turnId != null) {
            node.put("turn_id", run.turnId);
        }
        node.put("status", run.status != null ? run.status.name() : null);
        node.put("step", run.step);
        if (run.containerId != null) {
            node.put("container_id", run.containerId);
        }
        if (run.prompt != null) {
            node.put("prompt", run.prompt);
        }
        if (run.error != null) {
            node.put("error", run.error);
        }
        if (run.startedAt > 0L) {
            node.put("started_at", run.startedAt);
        }
        if (run.lastHeartbeatAt > 0L) {
            node.put("last_heartbeat_at", run.lastHeartbeatAt);
        }
        if (run.endedAt != null) {
            node.put("ended_at", run.endedAt);
        }
        int totalTokens = run.totalTokens;
        if (totalTokens == 0 && run.events != null) {
            for (TraceEvent ev : run.events) {
                if (ev.tokensIn() != null) totalTokens += ev.tokensIn();
                if (ev.tokensOut() != null) totalTokens += ev.tokensOut();
            }
        }
        node.put("tokens", totalTokens);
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
        sendJson(ctx, status, body, keepAlive, null);
    }

    /**
     * The one way a body leaves this handler. A body that could not be built is null, and null is a
     * server error: answering the status the caller asked for would put a 200 on a failure.
     */
    private void sendBody(ChannelHandlerContext ctx, HttpResponseStatus status, String body, boolean keepAlive) {
        if (body == null) {
            sendJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    "{\"error\":\"Internal server error\"}", false);
            return;
        }
        sendJson(ctx, status, body, keepAlive);
    }

    private void sendJson(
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

package com.agent.app.handlers;

import com.agent.app.auth.AuthFilter;
import com.agent.app.conversations.ConversationRecord;
import com.agent.app.auth.AuthVerifier.AuthPrincipal;
import com.agent.app.router.JsonResponses;
import com.agent.app.router.RouteHandler;
import com.agent.app.router.Router;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.services.LLMService;
import com.agent.app.services.RunAdmission.CapacityException;
import com.agent.app.services.LLMService.RunResult;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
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
    private final JsonResponses responses;

    public OpenaiHandler(LLMService llmService) {
        this(llmService, new ObjectMapper());
    }

    /** The mapper is a seam: a test hands in one that fails, to prove a failure is not a 200. */
    OpenaiHandler(LLMService llmService, ObjectMapper mapper) {
        this.mapper = mapper != null ? mapper : new ObjectMapper();
        this.responses = new JsonResponses(this.mapper);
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
            responses.sendBody(ctx, HttpResponseStatus.BAD_REQUEST, RunView.error(null, "Missing 'prompt' field"), keepAlive);
            return;
        }

        String requestedRunId = json.path("run_id").asText("");
        String runId;
        if (!requestedRunId.isBlank()) {
            try {
                runId = WorkspaceManager.validateRunId(requestedRunId.trim());
            } catch (IllegalArgumentException e) {
                responses.sendBody(ctx, HttpResponseStatus.BAD_REQUEST, RunView.error(null, e.getMessage()), keepAlive);
                return;
            }
            if (llmService.runExists(runId)) {
                responses.sendBody(ctx, HttpResponseStatus.CONFLICT, RunView.error(runId, "Run already exists: " + runId), keepAlive);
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
                responses.sendBody(ctx, HttpResponseStatus.BAD_REQUEST, RunView.error(runId, e.getMessage()), keepAlive);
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
            responses.sendBody(ctx, HttpResponseStatus.ACCEPTED, RunView.accepted(runId), keepAlive);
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
            responses.sendBody(ctx, HttpResponseStatus.BAD_REQUEST, RunView.error(null, "Missing 'run_id' field"), keepAlive);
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
                        responses.sendBody(ctx, mapErrorStatus(cause), RunView.error(runId, cause.getMessage()), keepAlive);
                        return;
                    }
                    if (record.status == RunStatus.COMPLETED) {
                        responses.sendBody(ctx, HttpResponseStatus.OK, RunView.result(new RunResult(record.runId, record.finalResponse)), keepAlive);
                        return;
                    }
                    try {
                        LLMService.checkResumable(record, retryRunning);
                    } catch (RuntimeException e) {
                        responses.sendBody(ctx, mapErrorStatus(e), RunView.error(runId, e.getMessage()), keepAlive);
                        return;
                    }
                    CompletableFuture<RunResult> future = llmService.resumeAsync(runId, retryRunning, userId);
                    if (future.isCompletedExceptionally()) {
                        completeRunAsync(ctx, keepAlive, runId, future);
                        return;
                    }
                    responses.sendBody(ctx, HttpResponseStatus.ACCEPTED, RunView.accepted(runId), keepAlive);
                })
        );
    }

    public void listRuns(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        Integer limit;
        try {
            limit = parseLimitParam(req);
        } catch (IllegalArgumentException e) {
            responses.sendBody(ctx, HttpResponseStatus.BAD_REQUEST, RunView.error(null, e.getMessage()), keepAlive);
            return;
        }
        llmService.listRunsAsync(callerUserId(ctx), limit).whenComplete((runs, err) ->
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        responses.sendBody(ctx, mapErrorStatus(cause), RunView.error(null, cause.getMessage()), keepAlive);
                        return;
                    }
                    responses.sendBody(ctx, HttpResponseStatus.OK, RunView.list(runs), keepAlive);
                })
        );
    }

    public void cancelRun(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        String runId = extractRunId(ctx, req);
        if (runId == null || runId.isBlank()) {
            responses.sendBody(ctx, HttpResponseStatus.BAD_REQUEST, RunView.error(null, "Missing run id"), keepAlive);
            return;
        }

        llmService.cancelRunAsync(runId, callerUserId(ctx)).whenComplete((record, err) ->
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        responses.sendBody(ctx, mapErrorStatus(cause), RunView.error(runId, cause.getMessage()), keepAlive);
                        return;
                    }
                    responses.sendBody(ctx, HttpResponseStatus.OK, RunView.detail(record), keepAlive);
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
            responses.sendBody(ctx, HttpResponseStatus.BAD_REQUEST, RunView.error(null, "Missing run id"), keepAlive);
            return;
        }

        llmService.getRunAsync(runId, callerUserId(ctx)).whenComplete((record, err) ->
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        responses.sendBody(ctx, mapErrorStatus(cause), RunView.error(runId, cause.getMessage()), keepAlive);
                        return;
                    }
                    responses.sendBody(ctx, HttpResponseStatus.OK, RunView.detail(record), keepAlive);
                })
        );
    }

    public void streamRunEvents(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        String runId = extractRunId(ctx, req);
        if (runId == null || runId.isBlank()) {
            responses.sendBody(ctx, HttpResponseStatus.BAD_REQUEST, RunView.error(null, "Missing run id"), keepAlive);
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
                        if (!sendRunFrame(ctx, terminal ? "done" : "update", snapshot)) {
                            return;
                        }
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
                        responses.sendBody(ctx, mapErrorStatus(cause), RunView.error(runId, cause.getMessage()), keepAlive);
                        return;
                    }

                    HttpResponse headers = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
                    headers.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream; charset=UTF-8");
                    headers.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-cache");
                    headers.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
                    headers.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
                    ctx.writeAndFlush(headers);

                    boolean terminal = isTerminal(record.status);
                    if (!sendRunFrame(ctx, terminal ? "done" : "snapshot", record)) {
                        return;
                    }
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
                                    responses.sendSse(ctx, "delta", delta);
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

    /**
     * One run frame. A run that cannot be serialized ends the stream instead of putting a null body on
     * it: a client that reads {@code data: null} as a run shows a run with no fields, and a frame that
     * has gone out cannot be taken back. Closing is what the channel's own close listener already
     * cleans up after, so the subscriptions go with it.
     */
    private boolean sendRunFrame(ChannelHandlerContext ctx, String eventName, RunRecord record) {
        if (responses.sendSse(ctx, eventName, RunView.detail(record))) {
            return true;
        }
        ctx.close();
        return false;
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
            responses.sendBody(ctx, HttpResponseStatus.BAD_REQUEST, RunView.error(null, "Invalid JSON body"), keepAlive);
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
                        Integer retryAfter = cause instanceof CapacityException capacityEx
                                ? capacityEx.retryAfterSeconds()
                                : null;
                        responses.sendBody(ctx, status, RunView.error(runId, cause.getMessage()), keepAlive, retryAfter);
                        return;
                    }
                    responses.sendBody(ctx, HttpResponseStatus.OK, RunView.result(result), keepAlive);
                })
        );
    }

    private HttpResponseStatus mapErrorStatus(Throwable cause) {
        if (cause instanceof CapacityException) {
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

}

package com.agent.app.handlers;

import com.agent.app.auth.AuthFilter;
import com.agent.app.conversations.ConversationRecord;
import com.agent.app.auth.AuthVerifier.AuthPrincipal;
import com.agent.app.router.JsonResponses;
import com.agent.app.router.RouteHandler;
import com.agent.app.router.Router;
import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.runs.RunStore;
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
import java.util.concurrent.atomic.AtomicLong;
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
                        responses.sendBody(ctx, mapErrorStatus(cause), RunView.error(runId, clientMessage(cause)), keepAlive);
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
                        responses.sendBody(ctx, mapErrorStatus(cause), RunView.error(null, clientMessage(cause)), keepAlive);
                        return;
                    }
                    responses.sendBody(ctx, HttpResponseStatus.OK, RunView.list(runs), keepAlive);
                })
        );
    }

    /** GET /errors: the caller's failed runs, with the exception that ended each one. */
    public void listFailures(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        Integer limit;
        try {
            limit = parseLimitParam(req);
        } catch (IllegalArgumentException e) {
            responses.sendBody(ctx, HttpResponseStatus.BAD_REQUEST, RunView.error(null, e.getMessage()), keepAlive);
            return;
        }
        llmService.listFailuresAsync(callerUserId(ctx), limit).whenComplete((runs, err) ->
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        responses.sendBody(ctx, mapErrorStatus(cause), RunView.error(null, clientMessage(cause)), keepAlive);
                        return;
                    }
                    responses.sendBody(ctx, HttpResponseStatus.OK, RunView.errors(runs), keepAlive);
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
                        responses.sendBody(ctx, mapErrorStatus(cause), RunView.error(runId, clientMessage(cause)), keepAlive);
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
                        responses.sendBody(ctx, mapErrorStatus(cause), RunView.error(runId, clientMessage(cause)), keepAlive);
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

        final Long afterCursor;
        try {
            afterCursor = parseAfterCursor(req);
        } catch (IllegalArgumentException e) {
            responses.sendBody(ctx, HttpResponseStatus.BAD_REQUEST, RunView.error(runId, e.getMessage()), keepAlive);
            return;
        }

        String userId = callerUserId(ctx);
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<AutoCloseable> subscriptionRef = new AtomicReference<>();
        AtomicReference<AutoCloseable> deltaSubscriptionRef = new AtomicReference<>();
        // Subscribe before reading the store so nothing emitted mid-read can slip through a gap.
        // Anything arriving before the initial/replay frame goes out buffers here and is deduped
        // against the replayed cursor when drained.
        AtomicBoolean headWritten = new AtomicBoolean(false);
        AtomicLong highWaterCursor = new AtomicLong(afterCursor != null ? afterCursor : 0L);
        java.util.Queue<RunEventBus.RunUpdate> beforeHead = new java.util.concurrent.ConcurrentLinkedQueue<>();

        AutoCloseable sub = llmService.subscribeRunUpdates(runId, update ->
                ctx.executor().execute(() -> {
                    if (closed.get() || !ctx.channel().isActive()) {
                        return;
                    }
                    if (!headWritten.get()) {
                        beforeHead.add(update);
                        return;
                    }
                    emitRunUpdate(ctx, update, highWaterCursor, closed, subscriptionRef, deltaSubscriptionRef);
                })
        );
        subscriptionRef.set(sub);
        ctx.channel().closeFuture().addListener(f -> {
            closed.set(true);
            closeQuietly(subscriptionRef.get());
            closeQuietly(deltaSubscriptionRef.get());
        });

        llmService.getRunReplayAsync(runId, afterCursor, userId).whenComplete((slice, err) ->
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
                        responses.sendBody(ctx, mapErrorStatus(cause), RunView.error(runId, clientMessage(cause)), keepAlive);
                        return;
                    }

                    HttpResponse headers = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
                    headers.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream; charset=UTF-8");
                    headers.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-cache");
                    headers.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
                    headers.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
                    ctx.writeAndFlush(headers);

                    RunRecord record = slice.record();
                    long replayCursor = slice.latestCursor();
                    highWaterCursor.accumulateAndGet(replayCursor, Math::max);
                    String frameId = replayCursor > 0L ? String.valueOf(replayCursor) : null;

                    boolean terminal = isTerminal(record.status);
                    String initialEvent = terminal ? "done" : (afterCursor != null ? "replay" : "snapshot");
                    List<RunRecord.TraceEvent> initialEvents = afterCursor != null
                            ? slice.events().stream().map(RunStore.CursorEvent::event).toList()
                            : record.events;
                    if (!sendRunFrame(ctx, frameId, initialEvent, record, initialEvents)) {
                        return;
                    }
                    headWritten.set(true);

                    for (RunEventBus.RunUpdate queued = beforeHead.poll(); queued != null; queued = beforeHead.poll()) {
                        if (queued.cursor() > 0L && queued.cursor() <= highWaterCursor.get()) {
                            continue;
                        }
                        emitRunUpdate(ctx, queued, highWaterCursor, closed, subscriptionRef, deltaSubscriptionRef);
                        if (closed.get()) {
                            return;
                        }
                    }

                    if (!terminal && !closed.get()) {
                        // Model output as it streams. Subscribed after headers and snapshot/replay so
                        // deltas never arrive ahead of them, and emitted without `id:` so browser
                        // Last-Event-ID stays anchored to the last durable Postgres rev cursor.
                        deltaSubscriptionRef.set(llmService.subscribeDeltas(runId, (kind, text) ->
                                ctx.executor().execute(() -> {
                                    if (closed.get() || !ctx.channel().isActive()) {
                                        return;
                                    }
                                    ObjectNode delta = mapper.createObjectNode();
                                    delta.put("kind", kind);
                                    delta.put("text", text);
                                    responses.sendSse(ctx, null, "delta", delta);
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

    private void emitRunUpdate(
            ChannelHandlerContext ctx,
            RunEventBus.RunUpdate update,
            AtomicLong highWaterCursor,
            AtomicBoolean closed,
            AtomicReference<AutoCloseable> subscriptionRef,
            AtomicReference<AutoCloseable> deltaSubscriptionRef
    ) {
        if (closed.get() || !ctx.channel().isActive() || update == null || update.summary() == null) {
            return;
        }
        if (update.cursor() > 0L) {
            long current = highWaterCursor.get();
            if (update.cursor() <= current) {
                return;
            }
            highWaterCursor.accumulateAndGet(update.cursor(), Math::max);
        }
        boolean terminal = isTerminal(update.summary().status);
        String eventName = terminal ? "done" : "update";
        String frameId = update.cursor() > 0L ? String.valueOf(update.cursor()) : null;
        List<RunRecord.TraceEvent> events = update.event() != null ? List.of(update.event()) : List.of();
        if (!sendRunFrame(ctx, frameId, eventName, update.summary(), events)) {
            return;
        }
        if (terminal && closed.compareAndSet(false, true)) {
            closeQuietly(subscriptionRef.get());
            closeQuietly(deltaSubscriptionRef.get());
            ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT)
                    .addListener(ChannelFutureListener.CLOSE);
        }
    }

    private static Long parseAfterCursor(FullHttpRequest req) {
        QueryStringDecoder qsd = new QueryStringDecoder(req.uri());
        List<String> param = qsd.parameters().get("afterSeq");
        String raw = (param != null && !param.isEmpty()) ? param.get(0) : req.headers().get("Last-Event-ID");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            if (parsed < 0L) {
                throw new IllegalArgumentException("afterSeq/Last-Event-ID must be non-negative");
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid afterSeq/Last-Event-ID cursor: " + raw);
        }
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
    private boolean sendRunFrame(
            ChannelHandlerContext ctx,
            String id,
            String eventName,
            RunRecord record,
            List<RunRecord.TraceEvent> events
    ) {
        if (responses.sendSse(ctx, id, eventName, RunView.detail(record, events))) {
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
                                : (status == HttpResponseStatus.SERVICE_UNAVAILABLE ? 5 : null);
                        // The caller still gets one fixed sentence, and the run keeps the exception:
                        // the detail belongs on the owner's authenticated view, not in the response.
                        llmService.noteFailure(runId, cause);
                        responses.sendBody(ctx, status, RunView.error(runId, clientMessage(cause)), keepAlive, retryAfter);
                        return;
                    }
                    responses.sendBody(ctx, HttpResponseStatus.OK, RunView.result(result), keepAlive);
                })
        );
    }

    /**
     * What the caller is told about a failure. A 4xx is the caller's own mistake and its wording is
     * the point; a 5xx is ours, and its message can carry a file path, a SQL fragment or a host name,
     * so it is logged and replaced with one fixed sentence.
     */
    private String clientMessage(Throwable cause) {
        if (cause == null) {
            return "Internal server error";
        }
        HttpResponseStatus status = mapErrorStatus(cause);
        // Only the 500 bucket is "we do not know what this was": a 502 from the model provider or a
        // 503 carries a message that was written for a reader.
        if (status == HttpResponseStatus.INTERNAL_SERVER_ERROR) {
            System.err.println("Request failed (" + status.code() + "): " + cause);
            return "Internal server error";
        }
        String message = cause.getMessage();
        return message == null || message.isBlank() ? status.reasonPhrase() : message;
    }

    /** Whether this failure, or anything it wraps, is an instance of {@code type}. */
    private static boolean hasCause(Throwable cause, Class<? extends Throwable> type) {
        for (Throwable current = cause; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    private HttpResponseStatus mapErrorStatus(Throwable cause) {
        if (cause instanceof CapacityException) {
            return HttpResponseStatus.TOO_MANY_REQUESTS;
        }
        if (cause instanceof com.agent.app.services.ModelCallException) {
            // The model provider is upstream of this service and its failure is the caller's to see.
            return HttpResponseStatus.BAD_GATEWAY;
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
        if (hasCause(cause, java.sql.SQLTransientException.class)) {
            // The database was momentarily unavailable: the pool was empty, the connection dropped,
            // or a transaction lost a deadlock. Nothing is wrong with the request, and asking again in
            // a few seconds is the right answer, not a 500 that blames the harness.
            return HttpResponseStatus.SERVICE_UNAVAILABLE;
        }
        if (cause instanceof IllegalStateException || cause instanceof CancellationException) {
            return HttpResponseStatus.CONFLICT;
        }
        return HttpResponseStatus.INTERNAL_SERVER_ERROR;
    }

}

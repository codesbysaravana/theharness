package com.agent.app.telemetry;

import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunRecord.TraceEvent;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;

/**
 * The harness's own spans: one trace per run, with the model calls, the tool calls, the sandbox
 * startup and the workspace operations under it, so a run's timeline can be read as one trace
 * instead of being reassembled from the event log.
 *
 * <p>This is compiled against the OpenTelemetry API only. The SDK and the OTLP exporter come from
 * the OpenTelemetry java agent the image carries ({@code OTEL_JAVA_AGENT} in {@code run-app.sh}),
 * which reads {@code OTEL_EXPORTER_OTLP_TRACES_ENDPOINT} and exports what these spans produce.
 * Without an agent, {@link GlobalOpenTelemetry} holds the no-op implementation: every call here
 * returns a no-op span, nothing is buffered, and the service starts and runs exactly as it did
 * before the instrumentation existed. That is the rule this class exists to keep.
 *
 * <p>Spans are parented explicitly rather than through whatever happens to be current, because a
 * run's model call and its tool calls do not always happen on the thread that started the run.
 */
public final class Telemetry {

    public static final String INSTRUMENTATION_NAME = "theharness";

    /** The run a trace belongs to. Searchable in Tempo as {@code { harness.run.id = "..." }}. */
    public static final AttributeKey<String> RUN_ID = AttributeKey.stringKey("harness.run.id");
    public static final AttributeKey<String> CONVERSATION_ID = AttributeKey.stringKey("harness.conversation.id");
    public static final AttributeKey<String> TURN_ID = AttributeKey.stringKey("harness.turn.id");
    public static final AttributeKey<String> USER_ID = AttributeKey.stringKey("harness.user.id");
    public static final AttributeKey<String> RUN_STATUS = AttributeKey.stringKey("harness.run.status");
    public static final AttributeKey<String> MODEL = AttributeKey.stringKey("harness.model");
    public static final AttributeKey<Long> STEP = AttributeKey.longKey("harness.step");
    public static final AttributeKey<Long> TOKENS_IN = AttributeKey.longKey("harness.tokens.input");
    public static final AttributeKey<Long> TOKENS_OUT = AttributeKey.longKey("harness.tokens.output");
    public static final AttributeKey<Double> COST_USD = AttributeKey.doubleKey("harness.cost.usd");
    public static final AttributeKey<Long> QUEUE_WAIT_MS = AttributeKey.longKey("harness.queue.wait_ms");
    public static final AttributeKey<Long> SANDBOX_WAIT_MS = AttributeKey.longKey("harness.sandbox.wait_ms");
    public static final AttributeKey<String> TOOL_NAME = AttributeKey.stringKey("harness.tool.name");
    public static final AttributeKey<String> TOOL_CALL_ID = AttributeKey.stringKey("harness.tool.call_id");
    public static final AttributeKey<Boolean> TOOL_FAILED = AttributeKey.booleanKey("harness.tool.failed");
    public static final AttributeKey<String> SANDBOX_BACKEND = AttributeKey.stringKey("harness.sandbox.backend");
    public static final AttributeKey<Boolean> SANDBOX_COLD_START = AttributeKey.booleanKey("harness.sandbox.cold_start");
    public static final AttributeKey<String> WORKSPACE_SCOPE = AttributeKey.stringKey("harness.workspace.scope");

    private Telemetry() {
    }

    /** Whether an SDK is actually listening. False means every span below is a no-op. */
    public static boolean enabled() {
        return GlobalOpenTelemetry.get() != OpenTelemetry.noop();
    }

    public static Tracer tracer() {
        return GlobalOpenTelemetry.getTracer(INSTRUMENTATION_NAME);
    }

    /** A span under an explicit parent. A null or invalid parent makes it a trace root. */
    public static Span start(String name, Span parent) {
        var builder = tracer().spanBuilder(name).setSpanKind(SpanKind.INTERNAL);
        if (parent != null && parent.getSpanContext().isValid()) {
            builder.setParent(io.opentelemetry.context.Context.root().with(parent));
        }
        return builder.startSpan();
    }

    /** The root span of a run: the whole trace, from admission to the last answer. */
    public static Span runSpan(RunRecord record, String model) {
        Span span = tracer().spanBuilder("run").setSpanKind(SpanKind.SERVER).startSpan();
        span.setAttribute(RUN_ID, record.runId);
        if (record.conversationId != null) {
            span.setAttribute(CONVERSATION_ID, record.conversationId);
        }
        if (record.turnId != null) {
            span.setAttribute(TURN_ID, record.turnId);
        }
        if (record.userId != null) {
            span.setAttribute(USER_ID, record.userId);
        }
        if (model != null) {
            span.setAttribute(MODEL, model);
        }
        span.setAttribute(QUEUE_WAIT_MS, Math.max(0L, record.queueWaitMs));
        return span;
    }

    /**
     * Closes a run span with what the run turned out to be: its status, how many model steps it
     * took, the tokens it spent and what those tokens cost at the model's published rate. A model
     * with no published rate gets no cost attribute rather than a guessed one.
     */
    public static void finishRun(Span span, RunRecord record, String model) {
        if (span == null || record == null) {
            return;
        }
        long tokensIn = 0L;
        long tokensOut = 0L;
        double cost = 0.0;
        boolean priced = false;
        if (record.events != null) {
            for (TraceEvent event : record.events) {
                if (event.tokensIn() != null) {
                    tokensIn += event.tokensIn();
                }
                if (event.tokensOut() != null) {
                    tokensOut += event.tokensOut();
                }
                if (event.costUsd() != null) {
                    cost += event.costUsd();
                    priced = true;
                }
            }
        }
        Double computed = ModelRates.costOf(model, tokensIn, tokensOut);
        span.setAttribute(TOKENS_IN, tokensIn);
        span.setAttribute(TOKENS_OUT, tokensOut);
        if (computed != null) {
            span.setAttribute(COST_USD, computed);
        } else if (priced) {
            span.setAttribute(COST_USD, cost);
        }
        span.setAttribute(SANDBOX_WAIT_MS, Math.max(0L, record.sandboxWaitMs));
        span.setAttribute(STEP, (long) record.step);
        if (record.status != null) {
            span.setAttribute(RUN_STATUS, record.status.name());
        }
        if (record.error != null && !record.error.isBlank()) {
            span.setStatus(StatusCode.ERROR, record.error);
        }
        span.end();
    }

    /** Marks a span failed. The caller still ends it, usually from a finally. */
    public static void markError(Span span, Throwable error) {
        if (span == null || error == null) {
            return;
        }
        span.recordException(error);
        span.setStatus(StatusCode.ERROR,
                error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
    }

    /** Ends a child span, marking it failed when the work under it threw. */
    public static void end(Span span, Throwable error) {
        if (span == null) {
            return;
        }
        markError(span, error);
        span.end();
    }
}

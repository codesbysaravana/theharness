package com.agent.app.runs;

import java.util.ArrayList;
import java.util.List;

public class RunRecord {

    public enum ToolCallStatus {
        PENDING,
        RUNNING,
        COMPLETED,
        FAILED
    }

    public record ToolCall(
            String callId,
            String name,
            String arguments,
            ToolCallStatus status,
            String output
    ) {}

    /**
     * Why a run stopped working, with the exception that caused it. The run's {@code error} is the
     * sentence a reader sees; this is the machine detail behind it, kept on the run rather than only
     * in the process log, so a page can show the class, the message and the frames of the throw.
     *
     * @param at         epoch millis when the failure was recorded
     * @param kind       the boundary that broke: model, sandbox, tool, store, lease, admission, internal
     * @param exception  the thrown class, fully qualified
     * @param message    its message, which may be null (an NPE carries none)
     * @param stackTrace the formatted stack trace, causes included
     * @param step       the step the run was on
     */
    public record Failure(
            long at,
            String kind,
            String exception,
            String message,
            String stackTrace,
            Integer step
    ) {}

    /**
     * One line of a run's timeline. {@code ts} is epoch millis from the harness clock at the moment the
     * event was made, so a run record on its own can say when each step happened. The event ids only
     * ever carried {@link System#nanoTime()}, which is not a wall clock.
     */
    public record TraceEvent(
            long ts,
            String id,
            String kind,
            int depth,
            String label,
            String meta,
            List<List<String>> detail,
            Long latencyMs,
            Integer tokensIn,
            Integer tokensOut,
            Double costUsd,
            ToolCallStatus status,
            String error
    ) {
        /** For a caller that does not hold a clock: the event happened now. */
        public TraceEvent(
                String id,
                String kind,
                int depth,
                String label,
                String meta,
                List<List<String>> detail,
                Long latencyMs,
                Integer tokensIn,
                Integer tokensOut,
                Double costUsd,
                ToolCallStatus status,
                String error
        ) {
            this(
                    System.currentTimeMillis(),
                    id, kind, depth, label, meta, detail,
                    latencyMs, tokensIn, tokensOut, costUsd, status, error
            );
        }
    }

    public String runId;
    public String userId;
    /** The conversation this run is a turn of. Null on records written before conversations existed. */
    public String conversationId;
    /** The turn this run executed. Null on records written before conversations existed. */
    public String turnId;
    public RunStatus status;
    public int step;
    public String lastResponseId;
    public String containerId;
    public List<ToolCall> currentToolCalls = new ArrayList<>();
    public List<TraceEvent> events = new ArrayList<>();
    public String prompt;
    public String finalResponse;
    public String error;
    /** Why the run failed, when it did. Null on a run that finished or is still going. */
    public Failure failure;
    public long startedAt;
    /**
     * When the harness accepted the run, before any model call. The gap between this and
     * {@link #sandboxReadyAt} is the run's startup, the window the README defines.
     */
    public long admittedAt;
    /**
     * When a sandbox container for this run was first confirmed running and ready for a command.
     * 0 on a run that never called {@code run_command}, because no container was ever made.
     */
    public long sandboxReadyAt;
    /**
     * Milliseconds this run spent waiting for a free sandbox container slot, summed over its tool
     * calls. 0 when it never waited, which is the usual case below the container limit.
     */
    public long sandboxWaitMs;
    /**
     * Milliseconds this run waited in the run queue for a free slot before it was admitted. 0 when
     * it started at once. It is not part of {@link #admittedAt} to {@link #sandboxReadyAt}: the clock
     * for a run's startup starts when the run gets its slot.
     */
    public long queueWaitMs;
    /** When the first model call of the run was sent. 0 before that happens. */
    public long firstModelCallAt;
    /**
     * When the first token of the first model call arrived, as the provider streamed it. 0 when the
     * run made no model call, or when the call did not stream, so this figure is only present for a
     * run that streamed: it is the provider's own latency, before any of this harness's work.
     */
    public long firstModelTokenAt;
    /** When the first tool call of the run started. 0 on a run that never called a tool. */
    public long firstToolCallAt;
    public long lastHeartbeatAt;
    public Long endedAt;
    public int totalTokens;

    /**
     * One copy of every field, so the two places that need a copy of a run (the store's state snapshot
     * and the event bus) cannot drift apart as fields are added.
     */
    public RunRecord copy() {
        RunRecord copy = new RunRecord();
        copy.runId = runId;
        copy.userId = userId;
        copy.conversationId = conversationId;
        copy.turnId = turnId;
        copy.status = status;
        copy.step = step;
        copy.lastResponseId = lastResponseId;
        copy.containerId = containerId;
        copy.currentToolCalls = currentToolCalls == null ? new ArrayList<>() : new ArrayList<>(currentToolCalls);
        copy.events = events == null ? new ArrayList<>() : new ArrayList<>(events);
        copy.prompt = prompt;
        copy.finalResponse = finalResponse;
        copy.error = error;
        copy.failure = failure;
        copy.startedAt = startedAt;
        copy.admittedAt = admittedAt;
        copy.sandboxReadyAt = sandboxReadyAt;
        copy.sandboxWaitMs = sandboxWaitMs;
        copy.queueWaitMs = queueWaitMs;
        copy.firstModelCallAt = firstModelCallAt;
        copy.firstModelTokenAt = firstModelTokenAt;
        copy.firstToolCallAt = firstToolCallAt;
        copy.lastHeartbeatAt = lastHeartbeatAt;
        copy.endedAt = endedAt;
        copy.totalTokens = totalTokens;
        return copy;
    }

    /** The same copy without the event log, which belongs in its own append-only file. */
    public RunRecord copyWithoutEvents() {
        RunRecord copy = copy();
        copy.events = new ArrayList<>();
        return copy;
    }

    public RunRecord() {}

    public RunRecord(String runId, String prompt) {
        this.runId = runId;
        this.prompt = prompt;
        this.status = RunStatus.IN_PROGRESS;
        this.step = 0;
        this.startedAt = System.currentTimeMillis();
        this.lastHeartbeatAt = this.startedAt;
    }
}

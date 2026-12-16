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
    public long startedAt;
    public long lastHeartbeatAt;
    public Long endedAt;
    public int totalTokens;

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

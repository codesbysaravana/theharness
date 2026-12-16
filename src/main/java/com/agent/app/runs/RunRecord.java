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

    public record TraceEvent(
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
    ) {}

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

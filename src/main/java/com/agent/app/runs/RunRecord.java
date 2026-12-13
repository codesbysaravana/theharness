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

    public String runId;
    public String userId;
    public RunStatus status;
    public int step;
    public String lastResponseId;
    public String containerId;
    public List<ToolCall> currentToolCalls = new ArrayList<>();
    public String prompt;
    public String finalResponse;

    public RunRecord() {}

    public RunRecord(String runId, String prompt) {
        this.runId = runId;
        this.prompt = prompt;
        this.status = RunStatus.IN_PROGRESS;
        this.step = 0;
    }
}

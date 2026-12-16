package com.agent.app.conversations;

import com.agent.app.runs.RunStatus;

/**
 * One user message in a conversation and the run that executed it.
 *
 * The turn is the durable half of a run: the run record holds the trace and dies with the
 * execution, the turn holds what was asked and what came back, in the order it was asked.
 */
public record Turn(
        String turnId,
        String conversationId,
        String runId,
        String prompt,
        RunStatus status,
        String response,
        String error,
        long createdAt,
        Long endedAt
) {

    public Turn {
        if (turnId == null || turnId.isBlank()) {
            throw new IllegalArgumentException("turnId must not be blank");
        }
        if (conversationId == null || conversationId.isBlank()) {
            throw new IllegalArgumentException("conversationId must not be blank");
        }
    }

    public static Turn started(String turnId, String conversationId, String runId, String prompt, long now) {
        return new Turn(turnId, conversationId, runId, prompt, RunStatus.IN_PROGRESS, null, null, now, null);
    }

    public Turn finished(RunStatus status, String response, String error, long now) {
        return new Turn(turnId, conversationId, runId, prompt, status, response, error, createdAt, now);
    }
}

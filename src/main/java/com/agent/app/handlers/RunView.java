package com.agent.app.handlers;

import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunRecord.ToolCall;
import com.agent.app.runs.RunRecord.TraceEvent;
import com.agent.app.runs.RunStatus;
import com.agent.app.services.LLMService.RunResult;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * What the API says about a run, in one place.
 *
 * A run record is the harness's own shape; this is the wire's. Keeping them apart means a field the
 * run keeps for itself does not appear in a response by accident, and a rename on one side does not
 * silently change what a console reads. Nothing here decides a status or reads a store: it turns a
 * record into nodes, and the writer turns nodes into bytes.
 */
final class RunView {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private RunView() {}

    /** GET /runs/{id} and the event stream's snapshot: everything a reader needs to draw a run. */
    static ObjectNode detail(RunRecord run) {
        return detail(run, run.events);
    }

    /** Same detail envelope carrying an explicit subset of events (for cursor replay and live updates). */
    static ObjectNode detail(RunRecord run, List<TraceEvent> eventsToInclude) {
        ObjectNode node = summaryFields(run);
        timingFields(node, run);
        if (run.lastResponseId != null) {
            node.put("last_response_id", run.lastResponseId);
        }
        if (run.finalResponse != null) {
            node.put("final_response", run.finalResponse);
        }
        if (run.failure != null) {
            node.set("failure", failure(run.failure));
        }
        ArrayNode calls = node.putArray("current_tool_calls");
        if (run.currentToolCalls != null) {
            for (ToolCall call : run.currentToolCalls) {
                ObjectNode callNode = calls.addObject();
                callNode.put("call_id", call.callId());
                callNode.put("name", call.name());
                callNode.put("arguments", call.arguments());
                callNode.put("status", call.status() != null ? call.status().name() : null);
                if (call.output() != null) {
                    callNode.put("output", call.output());
                }
            }
        }
        ArrayNode events = node.putArray("events");
        if (eventsToInclude != null) {
            for (TraceEvent event : eventsToInclude) {
                events.add(eventFields(event));
            }
        }
        return node;
    }

    /** GET /runs: the same run without the timeline, which is what a list needs. */
    static ObjectNode list(List<RunRecord> runs) {
        ObjectNode root = NODES.objectNode();
        ArrayNode items = root.putArray("runs");
        for (RunRecord run : runs) {
            items.add(summaryFields(run));
        }
        return root;
    }

    /**
     * GET /errors: the caller's failed runs with the exception behind each one, newest first. It
     * carries the same summary a list row does plus the failure, so the errors view does not have to
     * fetch every run again to draw its rows.
     */
    static ObjectNode errors(List<RunRecord> runs) {
        ObjectNode root = NODES.objectNode();
        ArrayNode items = root.putArray("errors");
        for (RunRecord run : runs) {
            ObjectNode node = summaryFields(run);
            if (run.conversationId != null) {
                node.put("conversation_id", run.conversationId);
            }
            if (run.failure != null) {
                node.set("failure", failure(run.failure));
            }
            items.add(node);
        }
        return root;
    }

    /** One failure, in the wire's spelling: snake_case, and no field a reader cannot use. */
    private static ObjectNode failure(RunRecord.Failure failure) {
        ObjectNode node = NODES.objectNode();
        node.put("at", failure.at());
        if (failure.kind() != null) {
            node.put("kind", failure.kind());
        }
        if (failure.exception() != null) {
            node.put("exception", failure.exception());
        }
        if (failure.message() != null) {
            node.put("message", failure.message());
        }
        if (failure.stackTrace() != null) {
            node.put("stack_trace", failure.stackTrace());
        }
        if (failure.step() != null) {
            node.put("step", failure.step());
        }
        return node;
    }

    /** The answer to a run that was accepted but has not finished. */
    static ObjectNode accepted(String runId) {
        ObjectNode node = NODES.objectNode();
        node.put("run_id", runId);
        node.put("status", RunStatus.IN_PROGRESS.name());
        return node;
    }

    /** The answer to a run that finished inside the request. */
    static ObjectNode result(RunResult result) {
        ObjectNode node = NODES.objectNode();
        node.put("run_id", result.runId());
        node.put("response", result.response());
        return node;
    }

    static ObjectNode error(String runId, String message) {
        ObjectNode node = NODES.objectNode();
        if (runId != null && !runId.isBlank()) {
            node.put("run_id", runId);
        }
        node.put("error", message != null ? message : "Unknown error");
        return node;
    }

    private static ObjectNode eventFields(TraceEvent event) {
        ObjectNode node = NODES.objectNode();
        node.put("id", event.id());
        node.put("ts", event.ts());
        node.put("kind", event.kind());
        node.put("depth", event.depth());
        node.put("label", event.label());
        if (event.meta() != null) {
            node.put("meta", event.meta());
        }
        if (event.detail() != null) {
            ArrayNode detail = node.putArray("detail");
            for (List<String> pair : event.detail()) {
                ArrayNode row = detail.addArray();
                for (String cell : pair) {
                    row.add(cell);
                }
            }
        }
        if (event.latencyMs() != null) {
            node.put("latency_ms", event.latencyMs());
        }
        if (event.tokensIn() != null) {
            node.put("tokens_in", event.tokensIn());
        }
        if (event.tokensOut() != null) {
            node.put("tokens_out", event.tokensOut());
        }
        if (event.costUsd() != null) {
            node.put("cost_usd", event.costUsd());
        }
        if (event.status() != null) {
            node.put("status", event.status().name());
        }
        if (event.error() != null) {
            node.put("error", event.error());
        }
        return node;
    }

    /**
     * The run's own timeline in epoch millis, plus the gaps worth reading directly. Startup is the gap
     * from admission to a sandbox ready for its first command, which is the window the README defines;
     * a run that never called a tool has no sandbox, so it has no startup figure.
     */
    private static void timingFields(ObjectNode node, RunRecord run) {
        if (run.admittedAt > 0L) {
            node.put("admitted_at", run.admittedAt);
        }
        if (run.firstModelCallAt > 0L) {
            node.put("first_model_call_at", run.firstModelCallAt);
        }
        if (run.firstModelTokenAt > 0L) {
            node.put("first_model_token_at", run.firstModelTokenAt);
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
        if (run.admittedAt > 0L && run.firstModelTokenAt >= run.admittedAt) {
            node.put("time_to_first_model_token_ms", run.firstModelTokenAt - run.admittedAt);
        }
        if (run.admittedAt > 0L && run.firstToolCallAt >= run.admittedAt) {
            node.put("time_to_first_tool_call_ms", run.firstToolCallAt - run.admittedAt);
        }
        if (run.admittedAt > 0L && run.endedAt != null && run.endedAt >= run.admittedAt) {
            node.put("total_ms", run.endedAt - run.admittedAt);
        }
    }

    private static ObjectNode summaryFields(RunRecord run) {
        ObjectNode node = NODES.objectNode();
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
            for (TraceEvent event : run.events) {
                if (event.tokensIn() != null) {
                    totalTokens += event.tokensIn();
                }
                if (event.tokensOut() != null) {
                    totalTokens += event.tokensOut();
                }
            }
        }
        node.put("tokens", totalTokens);
        return node;
    }
}

package com.agent.app.services;

import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunRecord.ToolCall;
import com.agent.app.runs.RunRecord.TraceEvent;
import com.agent.app.runs.RunStore;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

/**
 * A run's timeline. It makes each event, keeps them in the order they happened, and pushes every one
 * to the store and to whoever is watching. Everything a reader sees of a run goes through here, so
 * the shape of an event is decided in one place.
 */
final class TraceRecorder {

    private final RunStore runStore;
    private final RunEventBus eventBus;
    private final Clock clock;

    TraceRecorder(RunStore runStore, RunEventBus eventBus, Clock clock) {
        this.runStore = runStore;
        this.eventBus = eventBus;
        this.clock = clock;
    }

    /** The run started a step. */
    TraceEvent step(int stepNumber) {
        return new TraceEvent(
                clock.millis(),
                "ev-step-" + stepNumber,
                "step",
                0,
                "step " + stepNumber,
                null, null, null, null, null, null, null, null
        );
    }

    /** The run called the model, and what came back cost. */
    TraceEvent request(int stepNumber, String meta, long latencyMs, Integer tokensIn, Integer tokensOut) {
        return new TraceEvent(
                clock.millis(),
                "ev-req-" + stepNumber,
                "request",
                1,
                "POST /v1/responses",
                meta,
                null,
                latencyMs,
                tokensIn,
                tokensOut,
                null,
                null,
                null
        );
    }

    /** The model answered with text instead of another tool call, which ends the run. */
    TraceEvent message(int stepNumber) {
        return new TraceEvent(
                clock.millis(),
                "ev-msg-" + stepNumber,
                "message",
                2,
                "output_text",
                null, null, null, null, null, null, null, null
        );
    }

    /**
     * The sandbox pod's startup, split into the phases it actually spent its time in. One event per
     * pod, carrying the timestamps the cluster reported for it, so the split sits on the run instead
     * of in a log line someone has to line up by hand.
     */
    TraceEvent sandboxPhases(String phasesJson) {
        return new TraceEvent(
                clock.millis(),
                "ev-sandbox-phases",
                "sandbox",
                2,
                "sandbox startup phases",
                phasesJson,
                null, null, null, null, null, null, null
        );
    }

    /** The run ended badly, with the line the reader sees. */
    TraceEvent error(String label, String message) {
        return error(0, label, message);
    }

    TraceEvent error(int stepNumber, String label, String message) {
        String kindTag = (label == null || label.isBlank()) ? "error" : label.trim().replaceAll("[^a-zA-Z0-9]+", "-");
        return new TraceEvent(
                clock.millis(),
                "ev-err-" + stepNumber + "-" + kindTag,
                "error",
                0,
                label,
                null, null, null, null, null, null, null,
                message
        );
    }

    /**
     * The run died. The event carries the exception's class and the boundary it came from, so the
     * timeline says what broke as well as that something did; the frames themselves stay on the run.
     */
    TraceEvent failure(int stepNumber, RunRecord.Failure failure) {
        String thrown = failure != null && failure.exception() != null ? failure.exception() : "unknown";
        return new TraceEvent(
                clock.millis(),
                "ev-failure-" + stepNumber,
                "error",
                0,
                "run failed: " + simpleName(thrown),
                (failure != null && failure.kind() != null ? failure.kind() + " - " : "") + thrown,
                null, null, null, null, null, null,
                failure != null ? failure.message() : null
        );
    }

    private static String simpleName(String className) {
        if (className == null || className.isBlank()) {
            return "unknown";
        }
        int dot = className.lastIndexOf('.');
        return dot >= 0 ? className.substring(dot + 1) : className;
    }

    /** One tool call, re-emitted as it goes from pending to running to finished. */
    TraceEvent tool(ToolCall call, Long latencyMs) {
        return new TraceEvent(
                clock.millis(),
                "ev-tool-" + call.callId(),
                "tool",
                2,
                call.name(),
                call.arguments(),
                List.of(
                        List.of("call_id", call.callId() != null ? call.callId() : ""),
                        List.of("arguments", call.arguments() != null ? call.arguments() : "{}"),
                        List.of("output", call.output() != null ? call.output() : "— not returned —")
                ),
                latencyMs,
                null,
                null,
                null,
                call.status(),
                null
        );
    }

    /**
     * Records one event: in the run's own list, in the store's append-only log, then out to every
     * watcher. An event that carries an id replaces the earlier one with that id, so a tool call
     * keeps one place in the timeline as it changes state.
     */
    void emit(RunRecord record, TraceEvent event) {
        emit(record, event, 0L);
    }

    void emit(RunRecord record, TraceEvent event, long fencingToken) {
        if (record.events == null) {
            record.events = new ArrayList<>();
        }
        upsert(record.events, event);
        long cursor = fencingToken > 0L
                ? runStore.appendEventWithCursor(record.runId, event, fencingToken)
                : runStore.appendEventWithCursor(record.runId, event);
        eventBus.publishEvent(cursor, snapshotOf(record), event);
    }

    /** Writes the record down and hands the new snapshot to every watcher. */
    void save(RunRecord record) {
        save(record, 0L);
    }

    void save(RunRecord record, long fencingToken) {
        record.lastHeartbeatAt = clock.millis();
        long cursor = fencingToken > 0L
                ? runStore.saveWithCursor(record, fencingToken)
                : runStore.saveWithCursor(record);
        eventBus.publishState(cursor, snapshotOf(record));
    }

    /** Drops the half-streamed text a watcher may be holding, once a model call is done with it. */
    void clearPartial(String runId) {
        eventBus.clearPartial(runId);
    }

    /** Collects a tool's output and emits it in batches rather than once per line. */
    StdoutBatcher stdoutBatcher(RunRecord record) {
        return stdoutBatcher(record, "tool");
    }

    StdoutBatcher stdoutBatcher(RunRecord record, String callId) {
        return new StdoutBatcher(record, callId, 0L);
    }

    StdoutBatcher stdoutBatcher(RunRecord record, String callId, long fencingToken) {
        return new StdoutBatcher(record, callId, fencingToken);
    }

    final class StdoutBatcher {
        private final RunRecord record;
        private final String callId;
        private final long fencingToken;
        private final StringBuilder pending = new StringBuilder();
        private long lastFlushMs = 0L;
        private int chunkSeq = 0;

        StdoutBatcher(RunRecord record, String callId, long fencingToken) {
            this.record = record;
            this.callId = (callId != null && !callId.isBlank()) ? callId : "tool";
            this.fencingToken = fencingToken;
        }

        void append(String chunk) {
            if (chunk == null || chunk.isEmpty()) {
                return;
            }
            pending.append(chunk);
            long now = clock.millis();
            if (now - lastFlushMs >= 250L || pending.length() >= 1024) {
                flushAt(now);
            }
        }

        void flush() {
            flushAt(clock.millis());
        }

        private void flushAt(long now) {
            if (pending.isEmpty()) {
                return;
            }
            String text = pending.toString();
            pending.setLength(0);
            lastFlushMs = now;
            emit(record, new TraceEvent(
                    clock.millis(),
                    "ev-stdout-" + callId + "-" + (chunkSeq++),
                    "stdout",
                    3,
                    "stdout",
                    text,
                    null, null, null, null, null, null, null
            ), fencingToken);
        }
    }

    private static void upsert(List<TraceEvent> events, TraceEvent event) {
        if (event.id() != null && !event.id().isBlank()) {
            for (int idx = 0; idx < events.size(); idx++) {
                if (event.id().equals(events.get(idx).id())) {
                    events.set(idx, event);
                    return;
                }
            }
        }
        events.add(event);
    }

    private static RunRecord snapshotOf(RunRecord source) {
        return source.copy();
    }
}

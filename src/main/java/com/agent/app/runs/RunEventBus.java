package com.agent.app.runs;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * In-process fan-out of run snapshots to whoever is watching a run.
 *
 * The SSE endpoint subscribes per run id and closes its subscription when the channel goes away or
 * the run reaches a terminal state. Publishing never throws: one dead listener must not fail the run
 * that is being recorded, because the run record on disk is the thing that has to survive.
 */
public final class RunEventBus {

    private final Map<String, CopyOnWriteArrayList<Subscription>> subscribers = new ConcurrentHashMap<>();

    public AutoCloseable subscribe(String runId, Consumer<RunRecord> listener) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(listener, "listener must not be null");
        Subscription subscription = new Subscription(runId, listener);
        subscribers.computeIfAbsent(runId, id -> new CopyOnWriteArrayList<>()).add(subscription);
        return subscription;
    }

    public void publish(RunRecord snapshot) {
        if (snapshot == null || snapshot.runId == null) {
            return;
        }
        List<Subscription> forRun = subscribers.get(snapshot.runId);
        if (forRun == null || forRun.isEmpty()) {
            return;
        }
        for (Subscription subscription : forRun) {
            if (!subscription.open) {
                continue;
            }
            try {
                subscription.listener.accept(snapshot);
            } catch (RuntimeException e) {
                System.err.println("Run subscriber failed for " + snapshot.runId + ": " + e.getMessage());
            }
        }
    }

    public int subscriberCount(String runId) {
        List<Subscription> forRun = subscribers.get(runId);
        if (forRun == null) {
            return 0;
        }
        int open = 0;
        for (Subscription subscription : forRun) {
            if (subscription.open) {
                open++;
            }
        }
        return open;
    }

    private final class Subscription implements AutoCloseable {

        private final String runId;
        private final Consumer<RunRecord> listener;
        private volatile boolean open = true;

        private Subscription(String runId, Consumer<RunRecord> listener) {
            this.runId = runId;
            this.listener = listener;
        }

        @Override
        public void close() {
            if (!open) {
                return;
            }
            open = false;
            subscribers.computeIfPresent(runId, (id, list) -> {
                list.remove(this);
                return list.isEmpty() ? null : list;
            });
        }
    }
}

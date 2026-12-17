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
    private final Map<String, CopyOnWriteArrayList<DeltaSubscription>> deltaSubscribers = new ConcurrentHashMap<>();
    /** What the current model call has produced so far, per run and kind, so a late watcher catches up. */
    private final Map<String, Map<String, StringBuilder>> partial = new ConcurrentHashMap<>();

    /** A piece of model output as it arrives: kind is "text" or "reasoning". */
    @FunctionalInterface
    public interface DeltaListener {
        void onDelta(String kind, String text);
    }

    /**
     * Watches the model output of a run as it streams. The text produced so far by the current model
     * call is replayed first, so a watcher that connects mid-call does not miss the start of it.
     */
    public AutoCloseable subscribeDeltas(String runId, DeltaListener listener) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(listener, "listener must not be null");
        DeltaSubscription subscription = new DeltaSubscription(runId, listener);
        Map<String, StringBuilder> so = partial.computeIfAbsent(runId, id -> new java.util.LinkedHashMap<>());
        synchronized (so) {
            deltaSubscribers.computeIfAbsent(runId, id -> new CopyOnWriteArrayList<>()).add(subscription);
            for (Map.Entry<String, StringBuilder> entry : so.entrySet()) {
                if (entry.getValue().length() > 0) {
                    deliver(subscription, entry.getKey(), entry.getValue().toString());
                }
            }
        }
        return subscription;
    }

    public void publishDelta(String runId, String kind, String text) {
        if (runId == null || kind == null || text == null || text.isEmpty()) {
            return;
        }
        Map<String, StringBuilder> so = partial.computeIfAbsent(runId, id -> new java.util.LinkedHashMap<>());
        synchronized (so) {
            so.computeIfAbsent(kind, k -> new StringBuilder()).append(text);
            List<DeltaSubscription> forRun = deltaSubscribers.get(runId);
            if (forRun != null) {
                for (DeltaSubscription subscription : forRun) {
                    deliver(subscription, kind, text);
                }
            }
        }
    }

    /** The model call is over: its output is in the run record now, so stop replaying it. */
    public void clearPartial(String runId) {
        if (runId == null) {
            return;
        }
        Map<String, StringBuilder> so = partial.get(runId);
        if (so != null) {
            synchronized (so) {
                so.clear();
            }
        }
        if (!deltaSubscribers.containsKey(runId)) {
            partial.remove(runId, so);
        }
    }

    public int deltaSubscriberCount(String runId) {
        List<DeltaSubscription> forRun = deltaSubscribers.get(runId);
        return forRun == null ? 0 : forRun.size();
    }

    private static void deliver(DeltaSubscription subscription, String kind, String text) {
        if (!subscription.open) {
            return;
        }
        try {
            subscription.listener.onDelta(kind, text);
        } catch (RuntimeException e) {
            System.err.println("Delta subscriber failed for " + subscription.runId + ": " + e.getMessage());
        }
    }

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

    private final class DeltaSubscription implements AutoCloseable {

        private final String runId;
        private final DeltaListener listener;
        private volatile boolean open = true;

        private DeltaSubscription(String runId, DeltaListener listener) {
            this.runId = runId;
            this.listener = listener;
        }

        @Override
        public void close() {
            if (!open) {
                return;
            }
            open = false;
            deltaSubscribers.computeIfPresent(runId, (id, list) -> {
                list.remove(this);
                return list.isEmpty() ? null : list;
            });
            if (!deltaSubscribers.containsKey(runId)) {
                Map<String, StringBuilder> so = partial.get(runId);
                if (so != null) {
                    synchronized (so) {
                        if (so.isEmpty()) {
                            partial.remove(runId, so);
                        }
                    }
                }
            }
        }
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

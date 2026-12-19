package com.agent.app.runs;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * In-process fan-out of run updates to whoever is watching a run, optionally bridged across
 * harness instances via {@link Bridge} (e.g. Redis Pub/Sub).
 *
 * The SSE endpoint subscribes per run id and closes its subscription when the channel goes away or
 * the run reaches a terminal state. Publishing never throws: one dead listener or disconnected bus
 * must not fail the run that is being recorded, because the persisted run record is the source of truth.
 */
public final class RunEventBus {

    /** A piece of model output as it arrives: kind is "text" or "reasoning". */
    @FunctionalInterface
    public interface DeltaListener {
        void onDelta(String kind, String text);
    }

    /** Cursor-tagged update emitted for a persisted event or run-state transition. */
    public record RunUpdate(long cursor, RunRecord summary, RunRecord.TraceEvent event) {}

    @FunctionalInterface
    public interface UpdateListener {
        void onUpdate(RunUpdate update);
    }

    /** Optional cross-instance pub/sub transport attached by the application entrypoint. */
    public interface Bridge extends AutoCloseable {
        void onWatchStarted(String runId);

        void onWatchStopped(String runId);

        void publishEvent(String runId, long cursor, RunRecord summary, RunRecord.TraceEvent event);

        void publishState(String runId, long cursor, RunRecord summary);

        void publishDelta(String runId, String kind, String text);

        void publishClearPartial(String runId);

        default void publishCancel(String runId) {}

        @Override
        default void close() {}
    }

    private final Map<String, CopyOnWriteArrayList<Subscription>> subscribers = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<UpdateSubscription>> updateSubscribers = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<DeltaSubscription>> deltaSubscribers = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<CancelSubscription>> cancelSubscribers = new ConcurrentHashMap<>();
    /** What the current model call has produced so far, per run and kind, so a late watcher catches up. */
    private final Map<String, Map<String, StringBuilder>> partial = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> watchCounts = new ConcurrentHashMap<>();
    private volatile Bridge bridge;

    public void setBridge(Bridge bridge) {
        this.bridge = bridge;
        if (bridge != null) {
            watchCounts.forEach((runId, count) -> {
                if (count.get() > 0) {
                    safeBridge(() -> bridge.onWatchStarted(runId), "subscribe " + runId);
                }
            });
        }
    }

    /**
     * Watches the model output of a run as it streams. The text produced so far by the current model
     * call is replayed first, so a watcher that connects mid-call does not miss the start of it.
     */
    public AutoCloseable subscribeDeltas(String runId, DeltaListener listener) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(listener, "listener must not be null");
        DeltaSubscription subscription = new DeltaSubscription(runId, listener);
        incrementWatch(runId);
        try {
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
        } catch (RuntimeException e) {
            decrementWatch(runId);
            throw e;
        }
    }

    public void publishDelta(String runId, String kind, String text) {
        if (runId == null || kind == null || text == null || text.isEmpty()) {
            return;
        }
        deliverLocalDelta(runId, kind, text);
        Bridge activeBridge = bridge;
        if (activeBridge != null) {
            safeBridge(() -> activeBridge.publishDelta(runId, kind, text), "publishDelta " + runId);
        }
    }

    /** Called by remote bridge transport when another instance streamed a model delta. */
    public void deliverRemoteDelta(String runId, String kind, String text) {
        if (runId == null || kind == null || text == null || text.isEmpty()) {
            return;
        }
        deliverLocalDelta(runId, kind, text);
    }

    private void deliverLocalDelta(String runId, String kind, String text) {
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
        deliverRemoteClearPartial(runId);
        Bridge activeBridge = bridge;
        if (activeBridge != null) {
            safeBridge(() -> activeBridge.publishClearPartial(runId), "clearPartial " + runId);
        }
    }

    public void deliverRemoteClearPartial(String runId) {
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

    public AutoCloseable subscribeUpdates(String runId, UpdateListener listener) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(listener, "listener must not be null");
        UpdateSubscription subscription = new UpdateSubscription(runId, listener);
        incrementWatch(runId);
        updateSubscribers.computeIfAbsent(runId, id -> new CopyOnWriteArrayList<>()).add(subscription);
        return subscription;
    }

    public AutoCloseable subscribeCancel(String runId, Runnable listener) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(listener, "listener must not be null");
        CancelSubscription subscription = new CancelSubscription(runId, listener);
        incrementWatch(runId);
        cancelSubscribers.computeIfAbsent(runId, id -> new CopyOnWriteArrayList<>()).add(subscription);
        return subscription;
    }

    public void publishCancel(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        deliverRemoteCancel(runId);
        Bridge activeBridge = bridge;
        if (activeBridge != null) {
            safeBridge(() -> activeBridge.publishCancel(runId), "publishCancel " + runId);
        }
    }

    public void deliverRemoteCancel(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        List<CancelSubscription> forRun = cancelSubscribers.get(runId);
        if (forRun == null || forRun.isEmpty()) {
            return;
        }
        for (CancelSubscription subscription : forRun) {
            if (!subscription.open) {
                continue;
            }
            try {
                subscription.listener.run();
            } catch (RuntimeException e) {
                System.err.println("Cancel subscriber failed for " + runId + ": " + e.getMessage());
            }
        }
    }

    public AutoCloseable subscribe(String runId, Consumer<RunRecord> listener) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(listener, "listener must not be null");
        Subscription subscription = new Subscription(runId, listener);
        incrementWatch(runId);
        subscribers.computeIfAbsent(runId, id -> new CopyOnWriteArrayList<>()).add(subscription);
        return subscription;
    }

    public void publish(RunRecord snapshot) {
        if (snapshot == null || snapshot.runId == null) {
            return;
        }
        publishState(0L, snapshot);
    }

    /** Records an appended/updated TraceEvent locally and broadcasts a lightweight copy across instances. */
    public void publishEvent(long cursor, RunRecord fullSnapshot, RunRecord.TraceEvent event) {
        if (fullSnapshot == null || fullSnapshot.runId == null) {
            return;
        }
        RunRecord summary = fullSnapshot.copyWithoutEvents();
        deliverUpdate(fullSnapshot.runId, new RunUpdate(cursor, summary, event));
        deliverSnapshot(fullSnapshot);
        Bridge activeBridge = bridge;
        if (activeBridge != null) {
            safeBridge(() -> activeBridge.publishEvent(fullSnapshot.runId, cursor, summary, event),
                    "publishEvent " + fullSnapshot.runId);
        }
    }

    /** Records a run metadata/status save locally and broadcasts a lightweight summary across instances. */
    public void publishState(long cursor, RunRecord fullSnapshot) {
        if (fullSnapshot == null || fullSnapshot.runId == null) {
            return;
        }
        RunRecord summary = fullSnapshot.copyWithoutEvents();
        deliverUpdate(fullSnapshot.runId, new RunUpdate(cursor, summary, null));
        deliverSnapshot(fullSnapshot);
        Bridge activeBridge = bridge;
        if (activeBridge != null) {
            safeBridge(() -> activeBridge.publishState(fullSnapshot.runId, cursor, summary),
                    "publishState " + fullSnapshot.runId);
        }
    }

    /** Called by remote bridge transport when another instance persisted an event. */
    public void deliverRemoteEvent(String runId, long cursor, RunRecord summary, RunRecord.TraceEvent event) {
        if (runId == null || summary == null) {
            return;
        }
        deliverUpdate(runId, new RunUpdate(cursor, summary, event));
        if (subscribers.containsKey(runId)) {
            RunRecord withEvent = summary.copyWithoutEvents();
            if (event != null) {
                withEvent.events = new ArrayList<>(List.of(event));
            }
            deliverSnapshot(withEvent);
        }
    }

    /** Called by remote bridge transport when another instance saved run metadata/status. */
    public void deliverRemoteState(String runId, long cursor, RunRecord summary) {
        if (runId == null || summary == null) {
            return;
        }
        deliverUpdate(runId, new RunUpdate(cursor, summary, null));
        deliverSnapshot(summary);
    }

    private void deliverUpdate(String runId, RunUpdate update) {
        List<UpdateSubscription> forRun = updateSubscribers.get(runId);
        if (forRun == null || forRun.isEmpty()) {
            return;
        }
        for (UpdateSubscription subscription : forRun) {
            if (!subscription.open) {
                continue;
            }
            try {
                subscription.listener.onUpdate(update);
            } catch (RuntimeException e) {
                System.err.println("Run update subscriber failed for " + runId + ": " + e.getMessage());
            }
        }
    }

    private void deliverSnapshot(RunRecord snapshot) {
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
        int open = 0;
        List<Subscription> legacy = subscribers.get(runId);
        if (legacy != null) {
            for (Subscription subscription : legacy) {
                if (subscription.open) {
                    open++;
                }
            }
        }
        List<UpdateSubscription> updates = updateSubscribers.get(runId);
        if (updates != null) {
            for (UpdateSubscription subscription : updates) {
                if (subscription.open) {
                    open++;
                }
            }
        }
        return open;
    }

    private void incrementWatch(String runId) {
        AtomicInteger count = watchCounts.computeIfAbsent(runId, id -> new AtomicInteger(0));
        if (count.getAndIncrement() == 0) {
            Bridge activeBridge = bridge;
            if (activeBridge != null) {
                safeBridge(() -> activeBridge.onWatchStarted(runId), "subscribe " + runId);
            }
        }
    }

    private void decrementWatch(String runId) {
        watchCounts.computeIfPresent(runId, (id, count) -> {
            if (count.decrementAndGet() <= 0) {
                Bridge activeBridge = bridge;
                if (activeBridge != null) {
                    safeBridge(() -> activeBridge.onWatchStopped(runId), "unsubscribe " + runId);
                }
                return null;
            }
            return count;
        });
    }

    private static void safeBridge(Runnable action, String context) {
        try {
            action.run();
        } catch (RuntimeException e) {
            System.err.println("Event bus bridge error (" + context + "): " + e.getMessage());
        }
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
            decrementWatch(runId);
        }
    }

    private final class UpdateSubscription implements AutoCloseable {

        private final String runId;
        private final UpdateListener listener;
        private volatile boolean open = true;

        private UpdateSubscription(String runId, UpdateListener listener) {
            this.runId = runId;
            this.listener = listener;
        }

        @Override
        public void close() {
            if (!open) {
                return;
            }
            open = false;
            updateSubscribers.computeIfPresent(runId, (id, list) -> {
                list.remove(this);
                return list.isEmpty() ? null : list;
            });
            decrementWatch(runId);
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
            decrementWatch(runId);
        }
    }

    private final class CancelSubscription implements AutoCloseable {

        private final String runId;
        private final Runnable listener;
        private volatile boolean open = true;

        private CancelSubscription(String runId, Runnable listener) {
            this.runId = runId;
            this.listener = listener;
        }

        @Override
        public void close() {
            if (!open) {
                return;
            }
            open = false;
            cancelSubscribers.computeIfPresent(runId, (id, list) -> {
                list.remove(this);
                return list.isEmpty() ? null : list;
            });
            decrementWatch(runId);
        }
    }
}

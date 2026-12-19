package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.config.Config;
import com.agent.app.services.RunAdmission.CapacityException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class RedisAdmissionBackendTest {

    private static final class SharedInMemoryCluster implements RedisAdmissionBackend.Transport {
        final AtomicLong clockMs = new AtomicLong(1_000_000L);
        final Map<String, Long> active = new HashMap<>();
        final Deque<String> queue = new ArrayDeque<>();
        final Map<String, String> qmeta = new HashMap<>();
        final Map<String, Map<String, Long>> users = new HashMap<>();
        final List<Runnable> listeners = new CopyOnWriteArrayList<>();

        private void prune(long now) {
            active.entrySet().removeIf(e -> e.getValue() <= now);
            while (!queue.isEmpty()) {
                String head = queue.peekFirst();
                String meta = qmeta.get(head);
                if (meta == null) {
                    queue.pollFirst();
                    continue;
                }
                long dl = Long.parseLong(meta.substring(0, meta.indexOf('|')));
                if (dl < now) {
                    queue.pollFirst();
                    qmeta.remove(head);
                } else {
                    break;
                }
            }
            for (Map<String, Long> map : users.values()) {
                map.entrySet().removeIf(e -> e.getValue() <= now);
            }
        }

        @Override
        public synchronized long evalAcquire(String[] keys, String[] args) {
            String runId = args[0];
            long now = Long.parseLong(args[1]);
            long slotExp = Long.parseLong(args[2]);
            int maxConcurrent = Integer.parseInt(args[3]);
            int maxQueued = Integer.parseInt(args[4]);
            int maxPerUser = Integer.parseInt(args[5]);
            String userId = args[6];
            long deadline = Long.parseLong(args[7]);
            boolean allowQueue = "1".equals(args[8]);

            prune(now);
            Map<String, Long> userMap = users.computeIfAbsent(keys[3], k -> new HashMap<>());
            if (!userId.isEmpty() && maxPerUser > 0) {
                if (!userMap.containsKey(runId) && userMap.size() >= maxPerUser) {
                    return 2L;
                }
            }
            if (active.size() < maxConcurrent && queue.isEmpty()) {
                active.put(runId, slotExp);
                if (!userId.isEmpty()) {
                    userMap.put(runId, slotExp);
                }
                return 1L;
            }
            if (!allowQueue) {
                return 4L;
            }
            if (maxQueued <= 0 || queue.size() >= maxQueued) {
                return 3L;
            }
            queue.addLast(runId);
            qmeta.put(runId, deadline + "|" + userId);
            if (!userId.isEmpty()) {
                userMap.put(runId, deadline);
            }
            return 0L;
        }

        @Override
        public synchronized long evalPromote(String[] keys, String[] args) {
            String runId = args[0];
            long now = Long.parseLong(args[1]);
            long slotExp = Long.parseLong(args[2]);
            int maxConcurrent = Integer.parseInt(args[3]);
            String userId = args[4];

            prune(now);
            if (runId.equals(queue.peekFirst()) && active.size() < maxConcurrent) {
                queue.pollFirst();
                qmeta.remove(runId);
                active.put(runId, slotExp);
                if (!userId.isEmpty()) {
                    users.computeIfAbsent(keys[3], k -> new HashMap<>()).put(runId, slotExp);
                }
                return 1L;
            }
            String meta = qmeta.get(runId);
            if (meta == null) {
                return -1L;
            }
            long dl = Long.parseLong(meta.substring(0, meta.indexOf('|')));
            if (dl < now) {
                queue.remove(runId);
                qmeta.remove(runId);
                return -1L;
            }
            return 0L;
        }

        @Override
        public synchronized void evalRelease(String[] keys, String[] args) {
            String runId = args[0];
            String userId = args[1];
            active.remove(runId);
            queue.remove(runId);
            qmeta.remove(runId);
            if (!userId.isEmpty()) {
                Map<String, Long> userMap = users.get(keys[3]);
                if (userMap != null) {
                    userMap.remove(runId);
                }
            }
        }

        @Override
        public synchronized long evalRenew(String[] keys, String[] args) {
            String runId = args[0];
            long now = Long.parseLong(args[1]);
            long slotExp = Long.parseLong(args[2]);
            String userId = args[3];
            prune(now);
            if (!active.containsKey(runId)) {
                return 0L;
            }
            active.put(runId, slotExp);
            if (!userId.isEmpty()) {
                users.computeIfAbsent(keys[3], k -> new HashMap<>()).put(runId, slotExp);
            }
            return 1L;
        }

        @Override
        public void publishFreed(String channel) {
            for (Runnable r : listeners) {
                r.run();
            }
        }

        @Override
        public void onFreed(String channel, Runnable listener) {
            listeners.add(listener);
        }

        @Override
        public synchronized long countActive(String activeKey, long nowMs) {
            prune(nowMs);
            return active.size();
        }

        @Override
        public synchronized long countQueue(String queueKey) {
            return queue.size();
        }

        @Override
        public synchronized long countUser(String userKey, long nowMs) {
            prune(nowMs);
            Map<String, Long> userMap = users.get(userKey);
            return userMap != null ? userMap.size() : 0L;
        }

        @Override
        public void close() {}
    }

    private static Clock fixedClock(AtomicLong millis) {
        return new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
            @Override public long millis() { return millis.get(); }
        };
    }

    @Test
    void twoInstancesShareGlobalCapFifoQueueAndBackpressureRejection() throws Exception {
        SharedInMemoryCluster cluster = new SharedInMemoryCluster();
        Clock clock = fixedClock(cluster.clockMs);
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            RedisAdmissionBackend backendA = new RedisAdmissionBackend(cluster, "adm:", clock);
            RedisAdmissionBackend backendB = new RedisAdmissionBackend(cluster, "adm:", clock);

            // Global cap = 1 across pod A and pod B, queue size = 1, per-user cap = 4
            RunAdmission podA = new RunAdmission(1, 4, exec, backendA, Duration.ofSeconds(30), clock);
            RunAdmission podB = new RunAdmission(1, 4, exec, backendB, Duration.ofSeconds(30), clock);
            podA.configureQueue(1, Duration.ofSeconds(10));
            podB.configureQueue(1, Duration.ofSeconds(10));

            CountDownLatch podAEntered = new CountDownLatch(1);
            CountDownLatch allowPodAFinish = new CountDownLatch(1);

            CompletableFuture<String> run1 = podA.submit("user-1", "r1", waited -> {
                podAEntered.countDown();
                assertTrue(allowPodAFinish.await(5, TimeUnit.SECONDS));
                return "done-1";
            });
            assertTrue(podAEntered.await(5, TimeUnit.SECONDS));
            assertEquals(1, podB.activeRuns());

            // Pod B sees global cap full (1/1) -> enqueues r2 (queue depth = 1/1)
            List<String> order = new CopyOnWriteArrayList<>();
            CompletableFuture<String> run2 = podB.submit("user-2", "r2", waited -> {
                order.add("r2");
                return "done-2";
            });
            assertEquals(1, podA.queueDepth());

            // Third run on Pod A hits global queue backpressure (429 Retry-After)
            CompletableFuture<String> run3 = podA.submit("user-3", "r3", waited -> "never");
            assertTrue(run3.isCompletedExceptionally());
            CompletionException rejected = assertThrows(CompletionException.class, run3::join);
            assertTrue(rejected.getCause() instanceof CapacityException);
            assertTrue(rejected.getCause().getMessage().contains("Global run queue is full"));

            allowPodAFinish.countDown();
            assertEquals("done-1", run1.get(5, TimeUnit.SECONDS));
            assertEquals("done-2", run2.get(5, TimeUnit.SECONDS));
            assertEquals(List.of("r2"), order);
            assertEquals(0, podA.activeRuns());
            assertEquals(0, podB.queueDepth());
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void crashedWorkersExpiredSlotSelfHealsAutomatically() {
        SharedInMemoryCluster cluster = new SharedInMemoryCluster();
        Clock clock = fixedClock(cluster.clockMs);
        RedisAdmissionBackend backend = new RedisAdmissionBackend(cluster, "adm:", clock);

        assertEquals(AdmissionBackend.EnqueueState.ADMITTED,
                backend.tryAcquireOrEnqueue("r-crashed", "u1", 1, 1, 1, Duration.ofSeconds(10), 0L, true));
        assertEquals(AdmissionBackend.EnqueueState.REJECTED_USER_CAP,
                backend.tryAcquireOrEnqueue("r-next", "u1", 1, 1, 1, Duration.ofSeconds(10), 0L, true));

        // Simulate worker crash: advance past 10s slot TTL without release()
        cluster.clockMs.addAndGet(11_000L);
        assertEquals(0, backend.activeRuns());
        assertEquals(AdmissionBackend.EnqueueState.ADMITTED,
                backend.tryAcquireOrEnqueue("r-recovered", "u1", 1, 1, 1, Duration.ofSeconds(10), 0L, true));
    }

    @Test
    void aRenewedSlotHoldsTheCapPastItsOriginalDeadline() {
        SharedInMemoryCluster cluster = new SharedInMemoryCluster();
        Clock clock = fixedClock(cluster.clockMs);
        RedisAdmissionBackend backend = new RedisAdmissionBackend(cluster, "adm:", clock);

        assertEquals(AdmissionBackend.EnqueueState.ADMITTED,
                backend.tryAcquireOrEnqueue("r-live", "u1", 1, 1, 1, Duration.ofSeconds(10), 0L, true));

        // Past the original deadline, but the run says it is still working.
        cluster.clockMs.addAndGet(8_000L);
        assertTrue(backend.renew("r-live", "u1", Duration.ofSeconds(10)), "a live slot renews");
        cluster.clockMs.addAndGet(5_000L);
        assertEquals(1, backend.activeRuns(), "the renewed slot is still held at 13s");
        assertEquals(AdmissionBackend.EnqueueState.REJECTED_SLOTS_FULL,
                backend.tryAcquireOrEnqueue("r-other", "u2", 1, 1, 1, Duration.ofSeconds(10), 0L, false),
                "the cap still holds because the slot was renewed");

        // Without another renewal it expires at 18s, which is what lets a crashed run self-heal.
        cluster.clockMs.addAndGet(6_000L);
        assertEquals(0, backend.activeRuns());
        assertTrue(!backend.renew("r-live", "u1", Duration.ofSeconds(10)), "a slot that is gone does not renew");
    }

    /** Counts renewals and never loses the slot, so the test does not depend on Redis or timing races. */
    private static final class CountingBackend implements AdmissionBackend {
        final AtomicInteger renewals = new AtomicInteger();
        final Set<String> held = ConcurrentHashMap.newKeySet();

        @Override
        public EnqueueState tryAcquireOrEnqueue(String runId, String userId, int maxConcurrentRuns,
                                                int maxQueuedRuns, int maxRunsPerUser, Duration slotTtl,
                                                long queueDeadlineMs, boolean allowQueue) {
            held.add(runId);
            return EnqueueState.ADMITTED;
        }

        @Override
        public WaitState tryPromote(String runId, String userId, int maxConcurrentRuns, Duration slotTtl) {
            return WaitState.PROMOTED;
        }

        @Override
        public boolean renew(String runId, String userId, Duration slotTtl) {
            renewals.incrementAndGet();
            return held.contains(runId);
        }

        @Override
        public void release(String runId, String userId) {
            held.remove(runId);
        }

        @Override
        public int activeRuns() {
            return held.size();
        }

        @Override
        public int queueDepth() {
            return 0;
        }

        @Override
        public int activeRunsFor(String userId) {
            return 0;
        }
    }

    @Test
    void aDistributedRunKeepsItsSlotRenewedWhileItWorks() throws Exception {
        CountingBackend backend = new CountingBackend();
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            // A 1.5s deadline renews about once a second, so a 2.5s run must renew at least once.
            RunAdmission admission = new RunAdmission(4, 4, exec, backend, Duration.ofMillis(1_500L), Clock.systemUTC());
            CompletableFuture<String> run = admission.submit("user-1", "r-long", waited -> {
                Thread.sleep(2_500L);
                return "done";
            });
            assertEquals("done", run.get(10, TimeUnit.SECONDS));
            assertTrue(backend.renewals.get() >= 1,
                    "the slot was renewed " + backend.renewals.get() + " times while the run worked");
            assertTrue(backend.held.isEmpty(), "the slot is given back when the run ends");
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void liveRedisAdmissionEnforcesGlobalCapQueueBackpressureAndFifo() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getProperty("test.redis")),
                "Set -Dtest.redis=true to run against live Redis");
        String redisUri = Config.getRedisUri();
        Assumptions.assumeTrue(redisUri != null && !redisUri.isBlank(), "REDIS_URI not set");

        String prefix = "agenthandler:adm-it:" + UUID.randomUUID().toString().substring(0, 8) + ":";
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        try (RedisAdmissionBackend backendA = new RedisAdmissionBackend(redisUri, prefix, Clock.systemUTC());
             RedisAdmissionBackend backendB = new RedisAdmissionBackend(redisUri, prefix, Clock.systemUTC())) {
            RunAdmission podA = new RunAdmission(1, 3, exec, backendA, Duration.ofSeconds(15), Clock.systemUTC());
            RunAdmission podB = new RunAdmission(1, 3, exec, backendB, Duration.ofSeconds(15), Clock.systemUTC());
            podA.configureQueue(1, Duration.ofSeconds(10));
            podB.configureQueue(1, Duration.ofSeconds(10));

            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            CompletableFuture<String> r1 = podA.submit("u1", "run-1", w -> {
                entered.countDown();
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                return "ok-1";
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            CompletableFuture<String> r2 = podB.submit("u2", "run-2", w -> "ok-2");
            // Wait briefly for Lua enqueue visibility
            assertEquals(1, podA.queueDepth());

            CompletableFuture<String> r3 = podA.submit("u3", "run-3", w -> "rejected");
            assertTrue(r3.isCompletedExceptionally());
            CompletionException ex = assertThrows(CompletionException.class, r3::join);
            assertTrue(ex.getCause() instanceof CapacityException);

            releaseFirst.countDown();
            assertEquals("ok-1", r1.get(5, TimeUnit.SECONDS));
            assertEquals("ok-2", r2.get(5, TimeUnit.SECONDS));
            assertEquals(0, podA.activeRuns());
            assertEquals(0, podB.queueDepth());
        } finally {
            exec.shutdownNow();
        }
    }
}

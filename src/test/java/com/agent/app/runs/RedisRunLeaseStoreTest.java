package com.agent.app.runs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.config.Config;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class RedisRunLeaseStoreTest {

    private static final class InMemoryLuaTransport implements RedisRunLeaseStore.LuaTransport {
        record LeaseVal(String ownerToken, long expiresAtMs) {}

        final Map<String, LeaseVal> leases = new ConcurrentHashMap<>();
        final Map<String, Long> fences = new ConcurrentHashMap<>();
        final AtomicLong clockMs = new AtomicLong(1_000_000L);

        @Override
        public synchronized long evalAcquire(
                String leaseKey, String fenceKey, String instanceId, long ttlMs, long minEpochFloor
        ) {
            long now = clockMs.get();
            LeaseVal existing = leases.get(leaseKey);
            if (existing != null && existing.expiresAtMs() > now) {
                return -1L;
            }
            long cur = fences.getOrDefault(fenceKey, 0L);
            if (cur < minEpochFloor) {
                cur = minEpochFloor;
            }
            long next = cur + 1L;
            fences.put(fenceKey, next);
            leases.put(leaseKey, new LeaseVal(instanceId + ":" + next, now + ttlMs));
            return next;
        }

        @Override
        public synchronized long evalRenew(String leaseKey, String ownerToken, long ttlMs) {
            long now = clockMs.get();
            LeaseVal existing = leases.get(leaseKey);
            if (existing == null || existing.expiresAtMs() <= now || !existing.ownerToken().equals(ownerToken)) {
                return 0L;
            }
            leases.put(leaseKey, new LeaseVal(ownerToken, now + ttlMs));
            return 1L;
        }

        @Override
        public synchronized long evalRelease(String leaseKey, String ownerToken) {
            long now = clockMs.get();
            LeaseVal existing = leases.get(leaseKey);
            if (existing != null && existing.expiresAtMs() > now && existing.ownerToken().equals(ownerToken)) {
                leases.remove(leaseKey);
                return 1L;
            }
            return 0L;
        }

        @Override
        public void close() {}
    }

    @Test
    void expiredLeaseCanBeStolenAndPausedOwnerCannotDeleteOrRenewNewLease() {
        InMemoryLuaTransport transport = new InMemoryLuaTransport();
        RedisRunLeaseStore store = new RedisRunLeaseStore(transport, "test:");

        long tokenA = store.acquire("run-1", "inst-a", Duration.ofSeconds(10), 0L);
        assertEquals(1L, tokenA);
        assertThrows(LeaseConflictException.class,
                () -> store.acquire("run-1", "inst-b", Duration.ofSeconds(10), 0L));

        // Healthy renewal extends TTL while owned
        transport.clockMs.addAndGet(5_000L);
        assertTrue(store.renew("run-1", "inst-a", tokenA, Duration.ofSeconds(10)));

        // Instance A pauses past TTL; Instance B steals lease with higher token
        transport.clockMs.addAndGet(15_000L);
        long tokenB = store.acquire("run-1", "inst-b", Duration.ofSeconds(10), 0L);
        assertEquals(2L, tokenB);

        // Paused A wakes up: renew fails, release is a compare-and-delete no-op so B keeps its lock
        assertFalse(store.renew("run-1", "inst-a", tokenA, Duration.ofSeconds(10)));
        store.release("run-1", "inst-a", tokenA);

        // B's lease is untouched!
        assertTrue(store.renew("run-1", "inst-b", tokenB, Duration.ofSeconds(10)));
    }

    @Test
    void redisRestartStillRespectsPostgresEpochFloor() {
        InMemoryLuaTransport transport = new InMemoryLuaTransport();
        RedisRunLeaseStore store = new RedisRunLeaseStore(transport, "test:");

        // Simulate Redis losing keys after restart while Postgres already has writer_epoch = 5
        long tokenAfterRestart = store.acquire("run-restarted", "inst-a", Duration.ofSeconds(10), 5L);
        assertEquals(6L, tokenAfterRestart);
    }

    @Test
    void liveRedisLuaLeaseCompareRenewAndCompareDeleteRoundTrip() {
        Assumptions.assumeTrue("true".equals(System.getProperty("test.redis")),
                "Set -Dtest.redis=true to run against live Redis");
        String redisUri = Config.getRedisUri();
        Assumptions.assumeTrue(redisUri != null && !redisUri.isBlank(), "REDIS_URI not set");

        String prefix = "agenthandler:lease-it:" + UUID.randomUUID().toString().substring(0, 8) + ":";
        String runId = "run-" + UUID.randomUUID();
        try (RedisRunLeaseStore store = new RedisRunLeaseStore(redisUri, prefix)) {
            long t1 = store.acquire(runId, "inst-a", Duration.ofMillis(600), 3L);
            assertEquals(4L, t1);
            assertThrows(LeaseConflictException.class,
                    () -> store.acquire(runId, "inst-b", Duration.ofSeconds(5), 3L));

            // Stale token cannot renew or release
            assertFalse(store.renew(runId, "inst-a", t1 - 1, Duration.ofSeconds(5)));
            store.release(runId, "inst-a", t1 - 1);
            assertTrue(store.renew(runId, "inst-a", t1, Duration.ofSeconds(5)));

            store.release(runId, "inst-a", t1);
            long t2 = store.acquire(runId, "inst-b", Duration.ofSeconds(5), t1);
            assertTrue(t2 > t1);
            store.release(runId, "inst-b", t2);
        }
    }
}

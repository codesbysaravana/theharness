package com.agent.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.LeaseConflictException;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.runs.RunStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The reclaim pass is what makes a crashed instance's run end instead of sitting RUNNING for ever.
 * These tests drive it directly rather than through a second process: a stale record, a lease the
 * pass cannot take, and a timer that fires while the harness stays up.
 */
class RunReclaimTest {

    @Test
    void reclaimsAStaleRunAndLeavesTheRestAlone(@TempDir Path runsDir) {
        FileRunStore store = new FileRunStore(runsDir);
        long now = 2_000_000L;

        RunRecord stale = new RunRecord("run-stale", "p1");
        stale.status = RunStatus.RUNNING;
        stale.startedAt = now - 300_000L;
        stale.lastHeartbeatAt = now - 120_000L;
        store.save(stale);

        RunRecord fresh = new RunRecord("run-fresh", "p2");
        fresh.status = RunStatus.RUNNING;
        fresh.startedAt = now - 5_000L;
        fresh.lastHeartbeatAt = now - 1_000L;
        store.save(fresh);

        RunRecord finished = new RunRecord("run-done", "p3");
        finished.status = RunStatus.COMPLETED;
        finished.startedAt = now - 900_000L;
        finished.lastHeartbeatAt = now - 900_000L;
        store.save(finished);

        App.Reclaim reclaim = App.reapStaleRuns(store, now, 60_000L);

        assertEquals(1, reclaim.interrupted());
        assertEquals(Set.of("run-fresh"), reclaim.liveRunIds());
        RunRecord staleReloaded = store.load("run-stale").orElseThrow();
        assertEquals(RunStatus.INTERRUPTED, staleReloaded.status);
        assertEquals(now, staleReloaded.endedAt);
        assertNotNull(staleReloaded.error);
        assertEquals(RunStatus.RUNNING, store.load("run-fresh").orElseThrow().status);
        assertEquals(RunStatus.COMPLETED, store.load("run-done").orElseThrow().status);
    }

    @Test
    void aRunWhoseLeaseAnotherInstanceHoldsIsLeftRunningAndKeepsItsSandbox(@TempDir Path runsDir) {
        FileRunStore backing = new FileRunStore(runsDir);
        long now = 3_000_000L;

        RunRecord slow = new RunRecord("run-slow", "one long tool call, no checkpoint yet");
        slow.status = RunStatus.RUNNING;
        slow.startedAt = now - 600_000L;
        slow.lastHeartbeatAt = now - 300_000L;
        backing.save(slow);

        // A heartbeat goes stale during a single long step; the lease is what says who is alive.
        RunStore leaseHeldElsewhere = new RunStore() {
            @Override
            public void save(RunRecord record) {
                backing.save(record);
            }

            @Override
            public Optional<RunRecord> load(String runId) {
                return backing.load(runId);
            }

            @Override
            public List<RunRecord> listActive() {
                return backing.listActive();
            }

            @Override
            public RunLock acquireLock(String runId) {
                throw new LeaseConflictException("Run is already locked: " + runId);
            }
        };

        AtomicReference<Set<String>> keptLive = new AtomicReference<>();
        int reaped = App.reapOrphanedSandboxes(leaseHeldElsewhere, now, 60_000L, live -> {
            keptLive.set(live);
            return 0;
        });

        assertEquals(0, reaped);
        assertEquals(Set.of("run-slow"), keptLive.get(),
                "another instance holds the lease, so the run is alive there and its sandbox is not a leftover");
        assertEquals(RunStatus.RUNNING, backing.load("run-slow").orElseThrow().status);
    }

    @Test
    void theReclaimRunsOnItsOwnWhileTheProcessStaysUp() throws Exception {
        AtomicInteger passes = new AtomicInteger();
        ScheduledExecutorService scheduler = App.scheduleRunReclaim(passes::incrementAndGet, 20L);
        try {
            long deadline = System.currentTimeMillis() + 5_000L;
            while (passes.get() < 3 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertTrue(passes.get() >= 3,
                    "a process that stays up has to reclaim again, and this one reclaimed " + passes.get() + " time(s)");
        } finally {
            scheduler.shutdownNow();
        }
    }
}

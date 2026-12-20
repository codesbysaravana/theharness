package com.agent.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.workspace.WorkspaceManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class AppTest {

    @Test
    void reapOrphanedSandboxesMarksStaleRunsInterruptedAndKeepsTheSandboxOfARunThatMayBeLiveElsewhere(@TempDir Path runsDir) throws Exception {
        FileRunStore store = new FileRunStore(runsDir);
        long now = 1_000_000L;

        RunRecord fresh = new RunRecord("run-fresh", "p1");
        fresh.status = RunStatus.RUNNING;
        fresh.startedAt = now - 10_000L;
        fresh.lastHeartbeatAt = now - 5_000L;
        store.save(fresh);

        RunRecord stale = new RunRecord("run-stale", "p2");
        stale.status = RunStatus.IN_PROGRESS;
        stale.startedAt = now - 120_000L;
        stale.lastHeartbeatAt = now - 90_000L;
        store.save(stale);

        RunRecord legacyNoHeartbeat = new RunRecord("run-legacy", "p3");
        legacyNoHeartbeat.status = RunStatus.RUNNING;
        legacyNoHeartbeat.startedAt = now - 120_000L;
        legacyNoHeartbeat.lastHeartbeatAt = 0L;
        store.save(legacyNoHeartbeat);

        // Verify FileRunStore writes compact single-line JSON (no pretty printer)
        String rawJson = Files.readString(runsDir.resolve("run-fresh.json"));
        assertTrue(!rawJson.contains("\n"), "Checkpoint JSON should be compact without pretty-printer newlines");

        AtomicReference<Set<String>> keptLiveIds = new AtomicReference<>();
        int reaped = App.reapOrphanedSandboxes(store, now, 60_000L, live -> {
            keptLiveIds.set(live);
            return 2;
        });

        assertEquals(2, reaped);
        assertEquals(Set.of("run-fresh"), keptLiveIds.get(),
                "a run with a fresh heartbeat may be live in another replica, so its sandbox is not a leftover");
        assertEquals(RunStatus.RUNNING, store.load("run-fresh").orElseThrow().status);

        RunRecord staleReloaded = store.load("run-stale").orElseThrow();
        assertEquals(RunStatus.INTERRUPTED, staleReloaded.status);
        assertEquals(now, staleReloaded.endedAt);
        assertNotNull(staleReloaded.error);

        RunRecord legacyReloaded = store.load("run-legacy").orElseThrow();
        assertEquals(RunStatus.INTERRUPTED, legacyReloaded.status);
    }

    @Test
    void aRunAnotherInstanceHoldsTheLeaseForKeepsItsSandboxEvenWithAStaleHeartbeat(@TempDir Path runsDir) throws Exception {
        FileRunStore backing = new FileRunStore(runsDir);
        long now = 2_000_000L;

        // One long tool call with no checkpoint: the heartbeat is stale, but the run is alive.
        RunRecord slow = new RunRecord("run-slow", "p1");
        slow.status = RunStatus.RUNNING;
        slow.startedAt = now - 600_000L;
        slow.lastHeartbeatAt = now - 300_000L;
        backing.save(slow);

        com.agent.app.runs.RunStore leaseHeldElsewhere = new com.agent.app.runs.RunStore() {
            @Override
            public void save(RunRecord record) {
                backing.save(record);
            }

            @Override
            public java.util.Optional<RunRecord> load(String runId) {
                return backing.load(runId);
            }

            @Override
            public java.util.List<RunRecord> listAll() {
                return backing.listAll();
            }

            @Override
            public RunLock acquireLock(String runId) {
                throw new com.agent.app.runs.LeaseConflictException("Run is already locked: " + runId);
            }
        };

        AtomicReference<Set<String>> keptLiveIds = new AtomicReference<>();
        int reaped = App.reapOrphanedSandboxes(leaseHeldElsewhere, now, 60_000L, live -> {
            keptLiveIds.set(live);
            return 0;
        });

        assertEquals(0, reaped);
        assertEquals(Set.of("run-slow"), keptLiveIds.get(),
                "another instance holds the lease, so the run is alive there and its sandbox is not a leftover");
        assertEquals(RunStatus.RUNNING, backing.load("run-slow").orElseThrow().status);
    }

    @Test
    void prunesExpiredWorkspacesOnItsOwnWhileTheProcessStaysUp() throws Exception {
        AtomicInteger prunes = new AtomicInteger();
        ScheduledExecutorService scheduler = App.scheduleWorkspacePrune(prunes::incrementAndGet, 20L);
        try {
            long deadline = System.currentTimeMillis() + 5_000L;
            while (prunes.get() < 3 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertTrue(prunes.get() >= 3,
                    "a process that stays up has to prune again, and this one pruned " + prunes.get() + " time(s)");
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void aPruneKeepsTheWorkspaceOfARunThatIsStillRunning(@TempDir Path root) throws Exception {
        Path runsDir = root.resolve("runs");
        FileRunStore store = new FileRunStore(runsDir);
        RunRecord running = new RunRecord("run-live", "still going");
        running.status = RunStatus.RUNNING;
        running.conversationId = "conv-live";
        store.save(running);

        WorkspaceManager workspaces = new WorkspaceManager(root.resolve("workspaces"));
        Path live = workspaces.ensureConversationWorkspace("conv-live");
        Path expired = workspaces.ensureConversationWorkspace("conv-expired");
        long stale = System.currentTimeMillis() - Duration.ofDays(30).toMillis();
        Files.setLastModifiedTime(live, FileTime.fromMillis(stale));
        Path expiredFile = Files.writeString(expired.resolve("old.txt"), "delete me");
        Files.setLastModifiedTime(expiredFile, FileTime.fromMillis(stale));
        Files.setLastModifiedTime(expired, FileTime.fromMillis(stale));

        App.pruneExpiredWorkspaces(store, workspaces);

        assertTrue(Files.isDirectory(live), "a running run's workspace is not expired");
        assertTrue(Files.notExists(expired), "a workspace past retention is pruned");
    }
}

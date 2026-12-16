package com.agent.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class AppTest {

    @Test
    void reapOrphanedSandboxesMarksStaleRunsInterruptedAndSweepsEveryContainerOfTheEarlierProcess(@TempDir Path runsDir) throws Exception {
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
        assertEquals(Set.of(), keptLiveIds.get(), "nothing runs in the new process, so no container is kept");
        assertEquals(RunStatus.RUNNING, store.load("run-fresh").orElseThrow().status);

        RunRecord staleReloaded = store.load("run-stale").orElseThrow();
        assertEquals(RunStatus.INTERRUPTED, staleReloaded.status);
        assertEquals(now, staleReloaded.endedAt);
        assertNotNull(staleReloaded.error);

        RunRecord legacyReloaded = store.load("run-legacy").orElseThrow();
        assertEquals(RunStatus.INTERRUPTED, legacyReloaded.status);
    }
}

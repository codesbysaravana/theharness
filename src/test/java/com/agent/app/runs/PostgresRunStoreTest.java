package com.agent.app.runs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.config.Config;
import com.agent.app.runs.RunRecord.ToolCall;
import com.agent.app.runs.RunRecord.ToolCallStatus;
import com.agent.app.runs.RunRecord.TraceEvent;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class PostgresRunStoreTest {

    @Test
    void acquireLockRejectsContendedLeaseAndReleasesCleanly() throws Exception {
        List<String> executedSql = new ArrayList<>();
        DataSource contendedDs = stubDataSource(executedSql, false, 0, false);
        PostgresRunStore store = new PostgresRunStore(contendedDs, Duration.ofSeconds(30), "inst-1", Clock.systemUTC());

        assertThrows(LeaseConflictException.class, () -> store.acquireLock("run-busy"));
        assertTrue(executedSql.get(0).contains("INSERT INTO run_leases"));

        executedSql.clear();
        DataSource freeDs = stubDataSource(executedSql, true, 1, true);
        PostgresRunStore ownerStore = new PostgresRunStore(freeDs, Duration.ofSeconds(30), "inst-1", Clock.systemUTC());
        try (RunStore.RunLock lock = ownerStore.acquireLock("run-ok")) {
            assertEquals(1L, lock.fencingToken());
        }
        assertTrue(executedSql.stream().anyMatch(sql -> sql.contains("UPDATE run_leases") && sql.contains("owner_instance = NULL")));
    }

    @Test
    void listActiveAsksForUnfinishedRunsOnly() {
        List<String> executedSql = new ArrayList<>();
        PostgresRunStore store = new PostgresRunStore(
                stubDataSource(executedSql, true, 1, true), Duration.ofSeconds(30), "inst-1", Clock.systemUTC());

        assertTrue(store.listActive().isEmpty());

        assertEquals(1, executedSql.size());
        String sql = executedSql.get(0);
        assertTrue(sql.contains("status IN ('IN_PROGRESS', 'RUNNING')"), sql);
        assertTrue(sql.startsWith("SELECT"), sql);
    }

    @Test
    void heartbeatTriggersLeaseLostAndBlocksSubsequentWritesWithFencedRunException() throws Exception {
        List<String> executedSql = new ArrayList<>();
        DataSource ds = stubDataSource(executedSql, true, 1, true);
        java.util.concurrent.atomic.AtomicBoolean allowRenew = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger releaseCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        RunLeaseStore leaseStore = new RunLeaseStore() {
            @Override
            public long acquire(String runId, String instanceId, Duration ttl, long minEpochFloor) {
                return Math.max(1L, minEpochFloor + 1L);
            }

            @Override
            public boolean renew(String runId, String instanceId, long token, Duration ttl) {
                return allowRenew.get();
            }

            @Override
            public void release(String runId, String instanceId, long token) {
                releaseCalls.incrementAndGet();
            }
        };

        PostgresRunStore store = new PostgresRunStore(
                ds, leaseStore, Duration.ofMillis(120), Duration.ofMillis(20), "inst-1", Clock.systemUTC());
        java.util.concurrent.CountDownLatch lost = new java.util.concurrent.CountDownLatch(1);
        try (RunStore.RunLock lock = store.acquireLock("run-hb")) {
            assertEquals(1L, lock.fencingToken());
            lock.onLeaseLost(lost::countDown);
            allowRenew.set(false);
            assertTrue(lost.await(3, java.util.concurrent.TimeUnit.SECONDS));

            RunRecord rec = new RunRecord("run-hb", "hi");
            assertThrows(FencedRunException.class, () -> store.saveWithCursor(rec, lock.fencingToken()));
        }
        // Lease was lost, so close() must not blindly release a stolen lease
        assertEquals(0, releaseCalls.get());
    }

    @Test
    void fencedEpochThrowsOnSaveAndAppendEvent() {
        List<String> executedSql = new ArrayList<>();
        DataSource fencedDs = stubDataSource(executedSql, true, 0, false);
        PostgresRunStore store = new PostgresRunStore(fencedDs, Duration.ofSeconds(30), "inst-1", Clock.systemUTC());

        RunRecord record = new RunRecord("run-fenced", "hi");
        assertThrows(IllegalStateException.class, () -> store.saveWithEpoch(record, 1L));

        TraceEvent ev = new TraceEvent(100L, "ev-step-1", "step", 0, "step 1",
                null, null, null, null, null, null, null, null);
        assertThrows(IllegalStateException.class, () -> store.appendEventWithEpoch("run-fenced", ev, 1L));
    }

    @Test
    void listRecentUsesSeparateIndexFriendlyQueriesForUserAndAll() {
        List<String> executedSql = new ArrayList<>();
        DataSource ds = stubDataSource(executedSql, false, 0, false);
        PostgresRunStore store = new PostgresRunStore(ds, Duration.ofSeconds(30), "inst-1", Clock.systemUTC());

        store.listRecent("user-123", 20);
        store.listRecent(null, 20);
        store.listRecent("user-123", null);
        store.listRecent(null, null);

        assertEquals(4, executedSql.size());
        assertTrue(executedSql.get(0).contains("WHERE user_id = ?"));
        assertTrue(executedSql.get(0).contains("LIMIT ?"));
        assertTrue(!executedSql.get(0).contains("IS NULL"));
        assertTrue(!executedSql.get(1).contains("WHERE"));
        assertTrue(executedSql.get(1).contains("LIMIT ?"));
        assertTrue(executedSql.get(2).contains("WHERE user_id = ?"));
        assertTrue(!executedSql.get(2).contains("LIMIT"));
        assertTrue(!executedSql.get(3).contains("WHERE"));
        assertTrue(!executedSql.get(3).contains("LIMIT"));
    }

    @Test
    void liveSupabaseRoundTripOrderingIdempotencyAndFencing() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getProperty("test.postgres")),
                "Set -Dtest.postgres=true to run against live Supabase Postgres");
        String uri = Config.getDatabaseUri();
        Assumptions.assumeTrue(uri != null && !uri.isBlank(), "DATABASE_URI / SUPABASE_BACKEND_URI not set");

        AtomicLong nowA = new AtomicLong(1_000_000L);
        AtomicLong nowB = new AtomicLong(1_000_000L);
        Clock clockA = fixedClock(nowA);
        Clock clockB = fixedClock(nowB);

        String runId = "pg-it-" + UUID.randomUUID();
        String userId = UUID.randomUUID().toString();

        try (PostgresDataSource ds = new PostgresDataSource(uri)) {
            ds.ensureSchema();
            PostgresRunStore storeA = new PostgresRunStore(ds.dataSource(), Duration.ofSeconds(10), "inst-a", clockA);
            PostgresRunStore storeB = new PostgresRunStore(ds.dataSource(), Duration.ofSeconds(10), "inst-b", clockB);

            try {
                // 1. Acquire on A; B is blocked while lease is valid
                RunStore.RunLock lockA = storeA.acquireLock(runId);
                assertThrows(IllegalStateException.class, () -> storeB.acquireLock(runId));

                RunRecord rec = new RunRecord(runId, "verify postgres persistence");
                rec.userId = userId;
                rec.status = RunStatus.RUNNING;
                rec.step = 1;
                rec.totalTokens = 123;
                rec.currentToolCalls = List.of(new ToolCall("c1", "run_command", "{}", ToolCallStatus.RUNNING, null));
                storeA.save(rec);

                // 2. Append events + duplicate retries + tool RUNNING -> COMPLETED upgrade
                TraceEvent step1 = new TraceEvent(1001L, "ev-step-1", "step", 0, "step 1",
                        null, null, null, null, null, null, null, null);
                TraceEvent toolRun = new TraceEvent(1002L, "ev-tool-c1", "tool", 2, "run_command",
                        "{}", List.of(List.of("call_id", "c1")), null, null, null, null, ToolCallStatus.RUNNING, null);
                TraceEvent stdout0 = new TraceEvent(1003L, "ev-stdout-c1-0", "stdout", 3, "stdout",
                        "ok\n", null, null, null, null, null, null, null);
                TraceEvent toolDone = new TraceEvent(1004L, "ev-tool-c1", "tool", 2, "run_command",
                        "{}", List.of(List.of("call_id", "c1"), List.of("output", "exit_code: 0")),
                        15L, null, null, null, ToolCallStatus.COMPLETED, null);

                long stepRev = storeA.appendEventWithCursor(runId, step1);
                long toolRunRev = storeA.appendEventWithCursor(runId, toolRun);
                long stdoutRev = storeA.appendEventWithCursor(runId, stdout0);
                // Idempotent duplicates should not add rows, bump seq/rev, or reorder
                long dupStepRev = storeA.appendEventWithCursor(runId, step1);
                long dupStdoutRev = storeA.appendEventWithCursor(runId, stdout0);
                assertTrue(toolRunRev > stepRev);
                assertTrue(stdoutRev > toolRunRev);
                assertEquals(stdoutRev, dupStepRev);
                assertEquals(stdoutRev, dupStdoutRev);

                // Tool upgrade updates in-place keeping its original seq between step1 and stdout0,
                // while bumping rev past stdoutRev so cursor replay catches the transition
                long toolDoneRev = storeA.appendEventWithCursor(runId, toolDone);
                assertTrue(toolDoneRev > stdoutRev);

                RunStore.ReplaySlice deltaAfterStdout = storeA.loadReplay(runId, stdoutRev).orElseThrow();
                assertEquals(1, deltaAfterStdout.events().size());
                assertEquals("ev-tool-c1", deltaAfterStdout.events().get(0).event().id());
                assertEquals(ToolCallStatus.COMPLETED, deltaAfterStdout.events().get(0).event().status());
                assertEquals(toolDoneRev, deltaAfterStdout.latestCursor());

                RunRecord loaded = storeA.load(runId).orElseThrow();
                assertEquals(3, loaded.events.size());
                assertEquals("ev-step-1", loaded.events.get(0).id());
                assertEquals("ev-tool-c1", loaded.events.get(1).id());
                assertEquals(ToolCallStatus.COMPLETED, loaded.events.get(1).status());
                assertEquals("ev-stdout-c1-0", loaded.events.get(2).id());

                List<RunRecord> listed = storeA.listRecent(userId, 5);
                assertEquals(1, listed.size());
                assertEquals(123, listed.get(0).totalTokens);

                // 3. Lease expires -> B steals lock (epoch 2), A is fenced
                nowB.addAndGet(20_000L);
                try (RunStore.RunLock lockB = storeB.acquireLock(runId)) {
                    assertThrows(FencedRunException.class, () -> storeA.appendEvent(runId, new TraceEvent(
                            1005L, "ev-step-2-stale", "step", 0, "stale",
                            null, null, null, null, null, null, null, null
                    )));
                    assertThrows(FencedRunException.class, () -> storeA.saveWithCursor(rec, lockA.fencingToken()));

                    storeB.requestCancel(runId, nowB.get());
                    assertTrue(storeB.isCancelRequested(runId));
                    storeB.clearCancelRequest(runId, lockB.fencingToken());

                    rec.status = RunStatus.COMPLETED;
                    rec.finalResponse = "done on B";
                    storeB.saveWithCursor(rec, lockB.fencingToken());
                } finally {
                    try {
                        lockA.close();
                    } catch (RuntimeException ignored) {
                    }
                }

                RunRecord finalLoaded = storeB.load(runId).orElseThrow();
                assertEquals(RunStatus.COMPLETED, finalLoaded.status);
                assertEquals("done on B", finalLoaded.finalResponse);
                assertEquals(3, finalLoaded.events.size());
            } finally {
                try (Connection c = ds.dataSource().getConnection()) {
                    try (PreparedStatement p1 = c.prepareStatement("DELETE FROM runs WHERE run_id = ?")) {
                        p1.setString(1, runId);
                        p1.executeUpdate();
                    }
                    try (PreparedStatement p2 = c.prepareStatement("DELETE FROM run_leases WHERE run_id = ?")) {
                        p2.setString(1, runId);
                        p2.executeUpdate();
                    }
                }
            }
        }
    }

    @Test
    void saveSystemWritesWithoutALeaseAndLeavesTheFenceWhereItIs() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getProperty("test.postgres")),
                "Set -Dtest.postgres=true to run against live Supabase Postgres");
        String uri = Config.getDatabaseUri();
        Assumptions.assumeTrue(uri != null && !uri.isBlank(), "DATABASE_URI / SUPABASE_BACKEND_URI not set");

        String runId = "pg-sys-" + UUID.randomUUID();
        try (PostgresDataSource ds = new PostgresDataSource(uri)) {
            ds.ensureSchema();
            PostgresRunStore store = new PostgresRunStore(
                    ds.dataSource(), Duration.ofSeconds(10), "inst-sys", Clock.systemUTC());
            try {
                RunRecord rec = new RunRecord(runId, "written by the harness, not by a worker");
                rec.status = RunStatus.IN_PROGRESS;
                rec.startedAt = 1L;

                // No lease held: the fenced write is refused, the system write is not.
                assertThrows(FencedRunException.class, () -> store.save(rec));
                store.saveSystem(rec);
                assertEquals(RunStatus.IN_PROGRESS, store.load(runId).orElseThrow().status);

                // A system write over an existing row does not advance the epoch, so a worker that
                // holds the lease keeps it.
                RunRecord loaded = store.load(runId).orElseThrow();
                loaded.status = RunStatus.INTERRUPTED;
                loaded.endedAt = 2L;
                store.saveSystem(loaded);
                RunRecord after = store.load(runId).orElseThrow();
                assertEquals(RunStatus.INTERRUPTED, after.status);
                assertEquals(2L, after.endedAt);

                try (RunStore.RunLock lock = store.acquireLock(runId)) {
                    assertTrue(lock.fencingToken() > 0L, "a worker can still take the lease after a system write");
                }
            } finally {
                try (Connection c = ds.dataSource().getConnection()) {
                    try (PreparedStatement p1 = c.prepareStatement("DELETE FROM runs WHERE run_id = ?")) {
                        p1.setString(1, runId);
                        p1.executeUpdate();
                    }
                    try (PreparedStatement p2 = c.prepareStatement("DELETE FROM run_leases WHERE run_id = ?")) {
                        p2.setString(1, runId);
                        p2.executeUpdate();
                    }
                }
            }
        }
    }

    private static Clock fixedClock(AtomicLong millis) {
        return new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
            @Override public long millis() { return millis.get(); }
        };
    }

    private static DataSource stubDataSource(
            List<String> sqlLog,
            boolean claimReturnsRow,
            int updateCount,
            boolean cteOk
    ) {
        return (DataSource) Proxy.newProxyInstance(
                PostgresRunStoreTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        return stubConnection(sqlLog, claimReturnsRow, updateCount, cteOk);
                    }
                    return null;
                }
        );
    }

    private static Connection stubConnection(
            List<String> sqlLog,
            boolean claimReturnsRow,
            int updateCount,
            boolean cteOk
    ) {
        return (Connection) Proxy.newProxyInstance(
                PostgresRunStoreTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        String sql = (String) args[0];
                        sqlLog.add(sql);
                        return stubPreparedStatement(sql, claimReturnsRow, updateCount, cteOk);
                    }
                    if ("close".equals(method.getName())) {
                        return null;
                    }
                    return null;
                }
        );
    }

    private static PreparedStatement stubPreparedStatement(
            String sql,
            boolean claimReturnsRow,
            int updateCount,
            boolean cteOk
    ) {
        return (PreparedStatement) Proxy.newProxyInstance(
                PostgresRunStoreTest.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "executeUpdate" -> updateCount;
                    case "executeQuery" -> {
                        boolean hasRow = sql.contains("INSERT INTO run_leases")
                                ? claimReturnsRow
                                : sql.contains("INSERT INTO runs")
                                        ? updateCount > 0
                                        : !sql.stripLeading().startsWith("SELECT");
                        yield stubResultSet(hasRow, cteOk);
                    }
                    case "close" -> null;
                    default -> null;
                }
        );
    }

    private static ResultSet stubResultSet(boolean hasRow, boolean cteOk) {
        final boolean[] returned = {false};
        return (ResultSet) Proxy.newProxyInstance(
                PostgresRunStoreTest.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "next" -> {
                        if (!returned[0] && hasRow) {
                            returned[0] = true;
                            yield true;
                        }
                        yield false;
                    }
                    case "getLong" -> 1L;
                    case "getBoolean" -> cteOk;
                    case "getInt" -> 0;
                    case "close" -> null;
                    default -> null;
                }
        );
    }
}

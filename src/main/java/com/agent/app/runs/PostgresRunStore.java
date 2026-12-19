package com.agent.app.runs;

import com.agent.app.config.Config;
import com.agent.app.runs.RunRecord.ToolCall;
import com.agent.app.runs.RunRecord.ToolCallStatus;
import com.agent.app.runs.RunRecord.TraceEvent;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import javax.sql.DataSource;

/**
 * Postgres-backed {@link RunStore} (Supabase-compatible, including PgBouncer poolers).
 *
 * Uses distributed leases with monotonic fencing epochs ({@code run_leases}), atomic per-run
 * sequence numbers ({@code runs.next_seq}), and single-statement CTE upserts with deterministic
 * {@code (run_id, event_id)} uniqueness so concurrent or retried writers stay ordered and
 * idempotent.
 */
public class PostgresRunStore implements RunStore {

    private static final TypeReference<List<ToolCall>> TOOL_CALL_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<List<String>>> DETAIL_LIST_TYPE = new TypeReference<>() {};

    private static final String CLAIM_LEASE_SQL = """
            INSERT INTO run_leases (run_id, owner_instance, epoch, lease_expires_at)
            VALUES (?, ?, 1, ?)
            ON CONFLICT (run_id) DO UPDATE
                SET owner_instance = EXCLUDED.owner_instance,
                    epoch = run_leases.epoch + 1,
                    lease_expires_at = EXCLUDED.lease_expires_at
                WHERE run_leases.owner_instance IS NULL
                   OR run_leases.lease_expires_at < ?
            RETURNING epoch
            """;

    private static final String RENEW_LEASE_SQL = """
            UPDATE run_leases
            SET lease_expires_at = ?
            WHERE run_id = ? AND epoch = ?
            """;

    private static final String RELEASE_LEASE_SQL = """
            UPDATE run_leases
            SET owner_instance = NULL,
                lease_expires_at = 0
            WHERE run_id = ? AND epoch = ?
            """;

    private static final String UPSERT_RUN_SQL = """
            INSERT INTO runs (
                run_id, user_id, conversation_id, turn_id, status, step,
                last_response_id, container_id, current_tool_calls, prompt,
                final_response, error, total_tokens, next_seq, next_rev, writer_epoch,
                started_at, admitted_at, sandbox_ready_at, sandbox_wait_ms,
                queue_wait_ms, first_model_call_at, first_tool_call_at,
                last_heartbeat_at, ended_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, 1, 2, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (run_id) DO UPDATE
                SET user_id = EXCLUDED.user_id,
                    conversation_id = EXCLUDED.conversation_id,
                    turn_id = EXCLUDED.turn_id,
                    status = EXCLUDED.status,
                    step = EXCLUDED.step,
                    last_response_id = EXCLUDED.last_response_id,
                    container_id = EXCLUDED.container_id,
                    current_tool_calls = EXCLUDED.current_tool_calls,
                    prompt = EXCLUDED.prompt,
                    final_response = EXCLUDED.final_response,
                    error = EXCLUDED.error,
                    total_tokens = EXCLUDED.total_tokens,
                    next_rev = runs.next_rev + 1,
                    writer_epoch = EXCLUDED.writer_epoch,
                    started_at = EXCLUDED.started_at,
                    admitted_at = EXCLUDED.admitted_at,
                    sandbox_ready_at = EXCLUDED.sandbox_ready_at,
                    sandbox_wait_ms = EXCLUDED.sandbox_wait_ms,
                    queue_wait_ms = EXCLUDED.queue_wait_ms,
                    first_model_call_at = EXCLUDED.first_model_call_at,
                    first_tool_call_at = EXCLUDED.first_tool_call_at,
                    last_heartbeat_at = EXCLUDED.last_heartbeat_at,
                    ended_at = EXCLUDED.ended_at
                WHERE runs.writer_epoch <= EXCLUDED.writer_epoch
            RETURNING next_rev - 1 AS current_rev
            """;

    private static final String APPEND_EVENT_CTE_SQL = """
            WITH locked AS (
                SELECT next_seq, next_rev, writer_epoch
                FROM runs
                WHERE run_id = ?
                FOR UPDATE
            ),
            upsert AS (
                INSERT INTO run_events (
                    run_id, seq, rev, event_id, ts, kind, depth, label, meta, detail,
                    latency_ms, tokens_in, tokens_out, cost_usd, status, error, writer_epoch
                )
                SELECT ?, l.next_seq, l.next_rev, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?
                FROM locked l
                WHERE l.writer_epoch <= ?
                ON CONFLICT (run_id, event_id) DO UPDATE
                    SET ts = EXCLUDED.ts,
                        rev = EXCLUDED.rev,
                        detail = EXCLUDED.detail,
                        latency_ms = EXCLUDED.latency_ms,
                        status = EXCLUDED.status,
                        error = EXCLUDED.error,
                        writer_epoch = EXCLUDED.writer_epoch
                    WHERE run_events.status IN ('PENDING', 'RUNNING')
                      AND EXCLUDED.writer_epoch >= run_events.writer_epoch
                RETURNING (xmax = 0) AS inserted_new, rev
            ),
            bumped AS (
                UPDATE runs
                SET next_seq = next_seq + CASE
                        WHEN EXISTS (SELECT 1 FROM upsert WHERE inserted_new) THEN 1
                        ELSE 0
                    END,
                    next_rev = next_rev + CASE
                        WHEN EXISTS (SELECT 1 FROM upsert) THEN 1
                        ELSE 0
                    END,
                    writer_epoch = GREATEST(writer_epoch, ?),
                    last_heartbeat_at = ?
                WHERE run_id = ? AND writer_epoch <= ?
                RETURNING next_rev - 1 AS current_rev
            )
            SELECT EXISTS (SELECT 1 FROM bumped) AS ok,
                   COALESCE((SELECT rev FROM upsert LIMIT 1), (SELECT current_rev FROM bumped LIMIT 1), 0) AS rev
            """;

    private static final String RUN_COLUMNS = """
            run_id, user_id, conversation_id, turn_id, status, step,
            last_response_id, container_id, current_tool_calls, prompt,
            final_response, error, total_tokens, started_at, admitted_at,
            sandbox_ready_at, sandbox_wait_ms, queue_wait_ms,
            first_model_call_at, first_tool_call_at, last_heartbeat_at, ended_at
            """;

    private static final String LOAD_RUN_SQL = "SELECT " + RUN_COLUMNS + " FROM runs WHERE run_id = ?";

    private static final String LOAD_RUN_WITH_CURSOR_SQL =
            "SELECT " + RUN_COLUMNS + ", GREATEST(next_rev - 1, 0) AS current_rev FROM runs WHERE run_id = ?";

    private static final String LOAD_EVENTS_SQL = """
            SELECT rev, event_id, ts, kind, depth, label, meta, detail,
                   latency_ms, tokens_in, tokens_out, cost_usd, status, error
            FROM run_events
            WHERE run_id = ?
            ORDER BY seq ASC
            """;

    private static final String LOAD_EVENTS_AFTER_SQL = """
            SELECT rev, event_id, ts, kind, depth, label, meta, detail,
                   latency_ms, tokens_in, tokens_out, cost_usd, status, error
            FROM run_events
            WHERE run_id = ? AND rev > ?
            ORDER BY seq ASC
            """;

    private static final String LIST_ALL_RUNS_SQL =
            "SELECT " + RUN_COLUMNS + " FROM runs ORDER BY last_heartbeat_at DESC, started_at DESC, run_id ASC";

    private static final String LIST_ALL_RUNS_LIMIT_SQL =
            LIST_ALL_RUNS_SQL + " LIMIT ?";

    private static final String LIST_USER_RUNS_SQL =
            "SELECT " + RUN_COLUMNS + " FROM runs WHERE user_id = ? ORDER BY last_heartbeat_at DESC, started_at DESC, run_id ASC";

    private static final String LIST_USER_RUNS_LIMIT_SQL =
            LIST_USER_RUNS_SQL + " LIMIT ?";

    private static final class LeaseEntry {
        final ReentrantLock localLock = new ReentrantLock();
        int refs = 0;
        boolean holdsLease = false;
        long epoch = 0L;
    }

    private final DataSource dataSource;
    private final Duration leaseTtl;
    private final String instanceId;
    private final Clock clock;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConcurrentHashMap<String, LeaseEntry> leases = new ConcurrentHashMap<>();

    public PostgresRunStore(DataSource dataSource) {
        this(dataSource, Config.getRunLeaseTtl(), Config.getInstanceId(), Clock.systemUTC());
    }

    public PostgresRunStore(DataSource dataSource, Duration leaseTtl, String instanceId, Clock clock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        this.leaseTtl = Objects.requireNonNull(leaseTtl, "leaseTtl must not be null");
        if (leaseTtl.isZero() || leaseTtl.isNegative()) {
            throw new IllegalArgumentException("leaseTtl must be positive");
        }
        this.instanceId = (instanceId == null || instanceId.isBlank()) ? Config.getInstanceId() : instanceId;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public RunLock acquireLock(String runId) {
        requireRunId(runId);
        LeaseEntry entry = pin(runId);
        if (entry.localLock.isHeldByCurrentThread() || !entry.localLock.tryLock()) {
            unpin(runId, entry);
            throw new IllegalStateException("Run is already locked: " + runId);
        }

        long now = clock.millis();
        long expiresAt = now + leaseTtl.toMillis();
        long claimedEpoch;

        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(CLAIM_LEASE_SQL)) {
            ps.setString(1, runId);
            ps.setString(2, instanceId);
            ps.setLong(3, expiresAt);
            ps.setLong(4, now);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("Run is already locked: " + runId);
                }
                claimedEpoch = rs.getLong(1);
            }
        } catch (SQLException e) {
            entry.localLock.unlock();
            unpin(runId, entry);
            throw new IllegalStateException("Failed to acquire Postgres lease for run: " + runId, e);
        } catch (RuntimeException | Error e) {
            entry.localLock.unlock();
            unpin(runId, entry);
            throw e;
        }

        entry.holdsLease = true;
        entry.epoch = claimedEpoch;

        return () -> {
            try {
                if (entry.holdsLease) {
                    try (Connection conn = dataSource.getConnection();
                         PreparedStatement ps = conn.prepareStatement(RELEASE_LEASE_SQL)) {
                        ps.setString(1, runId);
                        ps.setLong(2, entry.epoch);
                        ps.executeUpdate();
                    } catch (SQLException e) {
                        System.err.println("Failed to release Postgres lease for run " + runId + ": " + e.getMessage());
                    }
                }
            } finally {
                entry.holdsLease = false;
                entry.epoch = 0L;
                entry.localLock.unlock();
                unpin(runId, entry);
            }
        };
    }

    @Override
    public void save(RunRecord record) {
        saveWithCursor(record);
    }

    @Override
    public long saveWithCursor(RunRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        requireRunId(record.runId);
        long now = clock.millis();

        try (Connection conn = dataSource.getConnection()) {
            long epoch = resolveAndRenewEpoch(conn, record.runId, now);
            return saveWithEpoch(conn, record, epoch, now);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save run record: " + record.runId, e);
        }
    }

    @Override
    public void appendEvent(String runId, TraceEvent event) {
        appendEventWithCursor(runId, event);
    }

    @Override
    public long appendEventWithCursor(String runId, TraceEvent event) {
        requireRunId(runId);
        Objects.requireNonNull(event, "event must not be null");
        long now = clock.millis();

        try (Connection conn = dataSource.getConnection()) {
            long epoch = resolveAndRenewEpoch(conn, runId, now);
            return appendEventWithEpoch(conn, runId, event, epoch, now);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to append event for run: " + runId, e);
        }
    }

    void saveWithEpoch(RunRecord record, long writerEpoch) {
        Objects.requireNonNull(record, "record must not be null");
        requireRunId(record.runId);
        try (Connection conn = dataSource.getConnection()) {
            saveWithEpoch(conn, record, writerEpoch, clock.millis());
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save run record: " + record.runId, e);
        }
    }

    long appendEventWithEpoch(String runId, TraceEvent event, long writerEpoch) {
        requireRunId(runId);
        Objects.requireNonNull(event, "event must not be null");
        try (Connection conn = dataSource.getConnection()) {
            return appendEventWithEpoch(conn, runId, event, writerEpoch, clock.millis());
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to append event for run: " + runId, e);
        }
    }

    @Override
    public Optional<RunRecord> load(String runId) {
        requireRunId(runId);
        try (Connection conn = dataSource.getConnection()) {
            RunRecord record;
            try (PreparedStatement ps = conn.prepareStatement(LOAD_RUN_SQL)) {
                ps.setString(1, runId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    record = mapRunRow(rs);
                }
            }
            record.events = loadEvents(conn, runId);
            return Optional.of(record);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load run record: " + runId, e);
        }
    }

    @Override
    public Optional<ReplaySlice> loadReplay(String runId, Long afterCursor) {
        requireRunId(runId);
        try (Connection conn = dataSource.getConnection()) {
            RunRecord record;
            long currentRev;
            try (PreparedStatement ps = conn.prepareStatement(LOAD_RUN_WITH_CURSOR_SQL)) {
                ps.setString(1, runId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    record = mapRunRow(rs);
                    currentRev = rs.getLong("current_rev");
                }
            }
            long after = afterCursor != null ? Math.max(0L, afterCursor) : 0L;
            List<CursorEvent> slice = afterCursor == null
                    ? loadCursorEvents(conn, runId, null)
                    : loadCursorEvents(conn, runId, after);
            long maxLoadedRev = currentRev;
            for (CursorEvent item : slice) {
                if (item.cursor() > maxLoadedRev) {
                    maxLoadedRev = item.cursor();
                }
            }
            if (afterCursor == null) {
                List<TraceEvent> allEvents = new ArrayList<>(slice.size());
                for (CursorEvent item : slice) {
                    allEvents.add(item.event());
                }
                record.events = allEvents;
            }
            return Optional.of(new ReplaySlice(record, Math.max(after, maxLoadedRev), slice));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load replay for run: " + runId, e);
        }
    }

    @Override
    public List<RunRecord> listAll() {
        return listRecent(null, null);
    }

    @Override
    public List<RunRecord> listRecent(String userId, Integer limit) {
        if (limit != null && limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        String sql;
        if (userId != null) {
            sql = limit != null ? LIST_USER_RUNS_LIMIT_SQL : LIST_USER_RUNS_SQL;
        } else {
            sql = limit != null ? LIST_ALL_RUNS_LIMIT_SQL : LIST_ALL_RUNS_SQL;
        }

        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            if (userId != null) {
                ps.setString(idx++, userId);
            }
            if (limit != null) {
                ps.setInt(idx, limit);
            }
            List<RunRecord> rows = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapRunRow(rs));
                }
            }
            return rows;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list run records", e);
        }
    }

    private long resolveAndRenewEpoch(Connection conn, String runId, long now) throws SQLException {
        LeaseEntry entry = leases.get(runId);
        if (entry == null || !entry.holdsLease || !entry.localLock.isHeldByCurrentThread()) {
            return 0L;
        }
        try (PreparedStatement ps = conn.prepareStatement(RENEW_LEASE_SQL)) {
            ps.setLong(1, now + leaseTtl.toMillis());
            ps.setString(2, runId);
            ps.setLong(3, entry.epoch);
            if (ps.executeUpdate() == 0) {
                throw new IllegalStateException("Run lease lost (fenced) for run: " + runId);
            }
        }
        return entry.epoch;
    }

    private long saveWithEpoch(Connection conn, RunRecord record, long writerEpoch, long now) throws SQLException {
        String toolCallsJson = writeJson(record.currentToolCalls == null ? List.of() : record.currentToolCalls);
        long cursor;
        try (PreparedStatement ps = conn.prepareStatement(UPSERT_RUN_SQL)) {
            int i = 1;
            ps.setString(i++, record.runId);
            setNullableString(ps, i++, record.userId);
            setNullableString(ps, i++, record.conversationId);
            setNullableString(ps, i++, record.turnId);
            ps.setString(i++, record.status != null ? record.status.name() : RunStatus.IN_PROGRESS.name());
            ps.setInt(i++, record.step);
            setNullableString(ps, i++, record.lastResponseId);
            setNullableString(ps, i++, record.containerId);
            ps.setString(i++, toolCallsJson);
            ps.setString(i++, record.prompt != null ? record.prompt : "");
            setNullableString(ps, i++, record.finalResponse);
            setNullableString(ps, i++, record.error);
            ps.setInt(i++, record.totalTokens);
            ps.setLong(i++, writerEpoch);
            ps.setLong(i++, record.startedAt);
            ps.setLong(i++, record.admittedAt);
            ps.setLong(i++, record.sandboxReadyAt);
            ps.setLong(i++, record.sandboxWaitMs);
            ps.setLong(i++, record.queueWaitMs);
            ps.setLong(i++, record.firstModelCallAt);
            ps.setLong(i++, record.firstToolCallAt);
            ps.setLong(i++, record.lastHeartbeatAt > 0L ? record.lastHeartbeatAt : now);
            setNullableLong(ps, i, record.endedAt);

            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("Run write fenced by newer epoch for run: " + record.runId);
                }
                cursor = rs.getLong(1);
            }
        }

        if (record.events != null && !record.events.isEmpty() && countEvents(conn, record.runId) == 0) {
            for (TraceEvent ev : record.events) {
                cursor = appendEventWithEpoch(conn, record.runId, ev, writerEpoch, now);
            }
        }
        return cursor;
    }

    private long appendEventWithEpoch(
            Connection conn,
            String runId,
            TraceEvent event,
            long writerEpoch,
            long now
    ) throws SQLException {
        String detailJson = event.detail() == null ? null : writeJson(event.detail());
        try (PreparedStatement ps = conn.prepareStatement(APPEND_EVENT_CTE_SQL)) {
            int i = 1;
            // locked
            ps.setString(i++, runId);
            // upsert SELECT ...
            ps.setString(i++, runId);
            ps.setString(i++, event.id() != null ? event.id() : ("ev-anon-" + System.nanoTime()));
            ps.setLong(i++, event.ts());
            ps.setString(i++, event.kind());
            ps.setInt(i++, event.depth());
            ps.setString(i++, event.label());
            setNullableString(ps, i++, event.meta());
            setNullableString(ps, i++, detailJson);
            setNullableLong(ps, i++, event.latencyMs());
            setNullableInt(ps, i++, event.tokensIn());
            setNullableInt(ps, i++, event.tokensOut());
            setNullableDouble(ps, i++, event.costUsd());
            setNullableString(ps, i++, event.status() != null ? event.status().name() : null);
            setNullableString(ps, i++, event.error());
            ps.setLong(i++, writerEpoch);
            // locked.writer_epoch <= ?
            ps.setLong(i++, writerEpoch);
            // bumped
            ps.setLong(i++, writerEpoch);
            ps.setLong(i++, now);
            ps.setString(i++, runId);
            ps.setLong(i, writerEpoch);

            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !rs.getBoolean(1)) {
                    throw new IllegalStateException("Run append fenced or run missing: " + runId);
                }
                return rs.getLong(2);
            }
        }
    }

    private int countEvents(Connection conn, String runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM run_events WHERE run_id = ?")) {
            ps.setString(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private List<TraceEvent> loadEvents(Connection conn, String runId) throws SQLException {
        List<CursorEvent> cursorEvents = loadCursorEvents(conn, runId, null);
        List<TraceEvent> events = new ArrayList<>(cursorEvents.size());
        for (CursorEvent item : cursorEvents) {
            events.add(item.event());
        }
        return events;
    }

    private List<CursorEvent> loadCursorEvents(Connection conn, String runId, Long afterRev) throws SQLException {
        List<CursorEvent> events = new ArrayList<>();
        String sql = afterRev == null ? LOAD_EVENTS_SQL : LOAD_EVENTS_AFTER_SQL;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, runId);
            if (afterRev != null) {
                ps.setLong(2, afterRev);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    events.add(new CursorEvent(rs.getLong("rev"), mapEventRow(rs)));
                }
            }
        }
        return events;
    }

    private TraceEvent mapEventRow(ResultSet rs) throws SQLException {
        String detailJson = rs.getString("detail");
        List<List<String>> detail = detailJson == null
                ? null
                : readJson(detailJson, DETAIL_LIST_TYPE);
        String statusRaw = rs.getString("status");
        ToolCallStatus status = statusRaw == null ? null : ToolCallStatus.valueOf(statusRaw);
        return new TraceEvent(
                rs.getLong("ts"),
                rs.getString("event_id"),
                rs.getString("kind"),
                rs.getInt("depth"),
                rs.getString("label"),
                rs.getString("meta"),
                detail,
                getNullableLong(rs, "latency_ms"),
                getNullableInt(rs, "tokens_in"),
                getNullableInt(rs, "tokens_out"),
                getNullableDouble(rs, "cost_usd"),
                status,
                rs.getString("error")
        );
    }

    private RunRecord mapRunRow(ResultSet rs) throws SQLException {
        RunRecord rec = new RunRecord();
        rec.runId = rs.getString("run_id");
        rec.userId = rs.getString("user_id");
        rec.conversationId = rs.getString("conversation_id");
        rec.turnId = rs.getString("turn_id");
        rec.status = RunStatus.valueOf(rs.getString("status"));
        rec.step = rs.getInt("step");
        rec.lastResponseId = rs.getString("last_response_id");
        rec.containerId = rs.getString("container_id");
        String toolCallsJson = rs.getString("current_tool_calls");
        rec.currentToolCalls = (toolCallsJson == null || toolCallsJson.isBlank())
                ? new ArrayList<>()
                : readJson(toolCallsJson, TOOL_CALL_LIST_TYPE);
        rec.events = new ArrayList<>();
        rec.prompt = rs.getString("prompt");
        rec.finalResponse = rs.getString("final_response");
        rec.error = rs.getString("error");
        rec.totalTokens = rs.getInt("total_tokens");
        rec.startedAt = rs.getLong("started_at");
        rec.admittedAt = rs.getLong("admitted_at");
        rec.sandboxReadyAt = rs.getLong("sandbox_ready_at");
        rec.sandboxWaitMs = rs.getLong("sandbox_wait_ms");
        rec.queueWaitMs = rs.getLong("queue_wait_ms");
        rec.firstModelCallAt = rs.getLong("first_model_call_at");
        rec.firstToolCallAt = rs.getLong("first_tool_call_at");
        rec.lastHeartbeatAt = rs.getLong("last_heartbeat_at");
        rec.endedAt = getNullableLong(rs, "ended_at");
        return rec;
    }

    private String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize JSON column", e);
        }
    }

    private <T> T readJson(String json, TypeReference<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to deserialize JSON column", e);
        }
    }

    private LeaseEntry pin(String runId) {
        return leases.compute(runId, (k, existing) -> {
            LeaseEntry entry = existing != null ? existing : new LeaseEntry();
            entry.refs++;
            return entry;
        });
    }

    private void unpin(String runId, LeaseEntry entry) {
        leases.computeIfPresent(runId, (k, existing) -> {
            if (existing != entry) {
                return existing;
            }
            existing.refs--;
            return existing.refs == 0 ? null : existing;
        });
    }

    private static void requireRunId(String runId) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }
    }

    private static void setNullableString(PreparedStatement ps, int index, String val) throws SQLException {
        if (val == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, val);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, val);
        }
    }

    private static void setNullableInt(PreparedStatement ps, int index, Integer val) throws SQLException {
        if (val == null) {
            ps.setNull(index, Types.INTEGER);
        } else {
            ps.setInt(index, val);
        }
    }

    private static void setNullableDouble(PreparedStatement ps, int index, Double val) throws SQLException {
        if (val == null) {
            ps.setNull(index, Types.DOUBLE);
        } else {
            ps.setDouble(index, val);
        }
    }

    private static Long getNullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static Integer getNullableInt(ResultSet rs, String col) throws SQLException {
        int val = rs.getInt(col);
        return rs.wasNull() ? null : val;
    }

    private static Double getNullableDouble(ResultSet rs, String col) throws SQLException {
        double val = rs.getDouble(col);
        return rs.wasNull() ? null : val;
    }
}

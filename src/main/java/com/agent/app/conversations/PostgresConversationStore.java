package com.agent.app.conversations;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import javax.sql.DataSource;

/**
 * Postgres-backed {@link ConversationStore}.
 *
 * Stores conversations and their ordered {@code turns} array in {@code conversations}, using a
 * thread-pinned transaction with {@code SELECT ... FOR UPDATE} during {@link #acquireLock(String)}
 * so concurrent turn updates across pods serialize cleanly even behind PgBouncer.
 */
public class PostgresConversationStore implements ConversationStore {

    private static final TypeReference<List<Turn>> TURN_LIST_TYPE = new TypeReference<>() {};

    private static final String COLUMNS =
            "conversation_id, user_id, title, created_at, updated_at, turns";

    private static final String UPSERT_SQL = """
            INSERT INTO conversations (conversation_id, user_id, title, created_at, updated_at, turns)
            VALUES (?, ?, ?, ?, ?, ?::jsonb)
            ON CONFLICT (conversation_id) DO UPDATE
                SET user_id = EXCLUDED.user_id,
                    title = EXCLUDED.title,
                    updated_at = EXCLUDED.updated_at,
                    turns = EXCLUDED.turns
            """;

    private static final String LOAD_SQL =
            "SELECT " + COLUMNS + " FROM conversations WHERE conversation_id = ?";

    private static final String LOCK_ROW_SQL =
            "SELECT conversation_id FROM conversations WHERE conversation_id = ? FOR UPDATE";

    private static final String FIND_BY_RUN_SQL = """
            SELECT %s
            FROM conversations
            WHERE turns @> ?::jsonb
            ORDER BY updated_at DESC
            LIMIT 1
            """.formatted(COLUMNS);

    private static final String LIST_ALL_SQL =
            "SELECT " + COLUMNS + " FROM conversations ORDER BY updated_at DESC, conversation_id ASC";

    private static final String LIST_ALL_LIMIT_SQL =
            LIST_ALL_SQL + " LIMIT ?";

    private static final String LIST_USER_SQL =
            "SELECT " + COLUMNS + " FROM conversations WHERE (user_id = ? OR user_id IS NULL) ORDER BY updated_at DESC, conversation_id ASC";

    private static final String LIST_USER_LIMIT_SQL =
            LIST_USER_SQL + " LIMIT ?";

    private final DataSource dataSource;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConcurrentHashMap<String, ReentrantLock> localLocks = new ConcurrentHashMap<>();
    private final ThreadLocal<PinnedTx> activeTx = new ThreadLocal<>();

    private record PinnedTx(String conversationId, Connection conn) {}

    public PostgresConversationStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    @Override
    public ConversationLock acquireLock(String conversationId) {
        ConversationRecord.validateConversationId(conversationId);
        ReentrantLock local = localLocks.computeIfAbsent(conversationId, k -> new ReentrantLock());
        local.lock();
        Connection conn = null;
        try {
            conn = dataSource.getConnection();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(LOCK_ROW_SQL)) {
                ps.setString(1, conversationId);
                ps.executeQuery().close();
            }
            activeTx.set(new PinnedTx(conversationId, conn));
            Connection pinnedConn = conn;
            return () -> {
                activeTx.remove();
                try {
                    try {
                        pinnedConn.commit();
                    } finally {
                        pinnedConn.setAutoCommit(true);
                        pinnedConn.close();
                    }
                } catch (SQLException e) {
                    try {
                        pinnedConn.rollback();
                    } catch (SQLException ignored) {
                    }
                    throw new IllegalStateException("Failed to commit conversation lock: " + conversationId, e);
                } finally {
                    local.unlock();
                    if (!local.hasQueuedThreads()) {
                        localLocks.remove(conversationId, local);
                    }
                }
            };
        } catch (SQLException | RuntimeException e) {
            activeTx.remove();
            if (conn != null) {
                try { conn.rollback(); } catch (SQLException ignored) {}
                try { conn.close(); } catch (SQLException ignored) {}
            }
            local.unlock();
            throw new IllegalStateException("Failed to acquire conversation lock: " + conversationId, e);
        }
    }

    @Override
    public void save(ConversationRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        ConversationRecord.validateConversationId(record.conversationId);
        String turnsJson = writeTurns(record.turns == null ? List.of() : record.turns);

        PinnedTx tx = activeTx.get();
        if (tx != null && tx.conversationId().equals(record.conversationId)) {
            try {
                executeUpsert(tx.conn(), record, turnsJson);
                return;
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to save conversation: " + record.conversationId, e);
            }
        }

        try (Connection conn = dataSource.getConnection()) {
            executeUpsert(conn, record, turnsJson);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save conversation: " + record.conversationId, e);
        }
    }

    private static void executeUpsert(Connection conn, ConversationRecord record, String turnsJson) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(UPSERT_SQL)) {
            ps.setString(1, record.conversationId);
            if (record.userId == null) {
                ps.setNull(2, Types.VARCHAR);
            } else {
                ps.setString(2, record.userId);
            }
            ps.setString(3, record.title != null ? record.title : "");
            ps.setLong(4, record.createdAt);
            ps.setLong(5, record.updatedAt);
            ps.setString(6, turnsJson);
            ps.executeUpdate();
        }
    }

    @Override
    public Optional<ConversationRecord> load(String conversationId) {
        ConversationRecord.validateConversationId(conversationId);
        PinnedTx tx = activeTx.get();
        if (tx != null && tx.conversationId().equals(conversationId)) {
            try {
                return loadWithConn(tx.conn(), conversationId);
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to load conversation: " + conversationId, e);
            }
        }

        try (Connection conn = dataSource.getConnection()) {
            return loadWithConn(conn, conversationId);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load conversation: " + conversationId, e);
        }
    }

    private Optional<ConversationRecord> loadWithConn(Connection conn, String conversationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(LOAD_SQL)) {
            ps.setString(1, conversationId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapRow(rs));
            }
        }
    }

    @Override
    public Optional<ConversationRecord> findByRunId(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        String probeJson = writeJson(List.of(java.util.Map.of("runId", runId)));
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(FIND_BY_RUN_SQL)) {
            ps.setString(1, probeJson);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapRow(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to look up conversation for run: " + runId, e);
        }
    }

    @Override
    public List<ConversationRecord> listAll() {
        return listRecent(null, null);
    }

    @Override
    public List<ConversationRecord> listRecent(String userId, Integer limit) {
        if (limit != null && limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        String sql;
        if (userId != null) {
            sql = limit != null ? LIST_USER_LIMIT_SQL : LIST_USER_SQL;
        } else {
            sql = limit != null ? LIST_ALL_LIMIT_SQL : LIST_ALL_SQL;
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
            List<ConversationRecord> rows = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapRow(rs));
                }
            }
            return rows;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list conversations", e);
        }
    }

    private ConversationRecord mapRow(ResultSet rs) throws SQLException {
        ConversationRecord rec = new ConversationRecord();
        rec.conversationId = rs.getString("conversation_id");
        rec.userId = rs.getString("user_id");
        rec.title = rs.getString("title");
        rec.createdAt = rs.getLong("created_at");
        rec.updatedAt = rs.getLong("updated_at");
        String turnsJson = rs.getString("turns");
        rec.turns = (turnsJson == null || turnsJson.isBlank())
                ? new ArrayList<>()
                : readTurns(turnsJson);
        return rec;
    }

    private String writeTurns(List<Turn> turns) {
        return writeJson(turns);
    }

    private String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize conversation JSON", e);
        }
    }

    private List<Turn> readTurns(String json) {
        try {
            return mapper.readValue(json, TURN_LIST_TYPE);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to deserialize conversation turns", e);
        }
    }
}

package com.agent.app.conversations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.config.Config;
import com.agent.app.runs.PostgresDataSource;
import com.agent.app.runs.RunStatus;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class PostgresConversationStoreTest {

    @Test
    void listRecentUsesSeparateIndexedQueriesForUserAndAll() {
        List<String> sqlLog = new ArrayList<>();
        DataSource stub = stubDataSource(sqlLog);
        PostgresConversationStore store = new PostgresConversationStore(stub);

        store.listRecent("user-1", 10);
        store.listRecent(null, 10);

        assertEquals(2, sqlLog.size());
        assertTrue(sqlLog.get(0).contains("WHERE (user_id = ? OR user_id IS NULL)"));
        assertTrue(!sqlLog.get(1).contains("WHERE"));
    }

    @Test
    void liveSupabaseConversationRoundTripLockAndFindByRunId() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getProperty("test.postgres")),
                "Set -Dtest.postgres=true to run against live Supabase Postgres");
        String uri = Config.getDatabaseUri();
        Assumptions.assumeTrue(uri != null && !uri.isBlank(), "DATABASE_URI / SUPABASE_BACKEND_URI not set");

        String convId = "conv-it-" + UUID.randomUUID();
        String runId = "run-conv-it-" + UUID.randomUUID();
        String userId = UUID.randomUUID().toString();

        try (PostgresDataSource ds = new PostgresDataSource(uri)) {
            ds.ensureSchema();
            PostgresConversationStore store = new PostgresConversationStore(ds.dataSource());
            ConversationService service = new ConversationService(store);

            try {
                ConversationRecord created = new ConversationRecord(convId, userId, "S3 workspace test", 1_000L);
                store.save(created);

                Turn turn = service.startTurn(convId, runId, "hello");
                service.finishTurn(convId, turn.turnId(), RunStatus.COMPLETED, "world", null);

                ConversationRecord loaded = store.load(convId).orElseThrow();
                assertEquals(1, loaded.turns.size());
                assertEquals("world", loaded.turns.get(0).response());
                assertEquals(RunStatus.COMPLETED, loaded.turns.get(0).status());

                ConversationRecord byRun = store.findByRunId(runId).orElseThrow();
                assertEquals(convId, byRun.conversationId);

                List<ConversationRecord> listed = store.listRecent(userId, 5);
                assertTrue(listed.stream().anyMatch(c -> c.conversationId.equals(convId)));
            } finally {
                try (Connection c = ds.dataSource().getConnection();
                     PreparedStatement ps = c.prepareStatement("DELETE FROM conversations WHERE conversation_id = ?")) {
                    ps.setString(1, convId);
                    ps.executeUpdate();
                }
            }
        }
    }

    private static DataSource stubDataSource(List<String> sqlLog) {
        return (DataSource) Proxy.newProxyInstance(
                PostgresConversationStoreTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        return stubConnection(sqlLog);
                    }
                    return null;
                }
        );
    }

    private static Connection stubConnection(List<String> sqlLog) {
        return (Connection) Proxy.newProxyInstance(
                PostgresConversationStoreTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        String sql = (String) args[0];
                        sqlLog.add(sql);
                        return stubPs();
                    }
                    return null;
                }
        );
    }

    private static PreparedStatement stubPs() {
        return (PreparedStatement) Proxy.newProxyInstance(
                PostgresConversationStoreTest.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "executeUpdate" -> 1;
                    case "executeQuery" -> emptyRs();
                    default -> null;
                }
        );
    }

    private static ResultSet emptyRs() {
        return (ResultSet) Proxy.newProxyInstance(
                PostgresConversationStoreTest.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "next" -> false;
                    default -> null;
                }
        );
    }
}

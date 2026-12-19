package com.agent.app.runs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zaxxer.hikari.HikariConfig;

import org.junit.jupiter.api.Test;

class PostgresDataSourceTest {

    @Test
    void configuresSupabasePoolerWithSslAndPrepareThresholdZero() {
        HikariConfig cfg = PostgresDataSource.buildHikariConfig(
                "postgresql://postgres.proj:pa%40ss@aws-1-ap-southeast-1.pooler.supabase.com:6543/postgres"
        );

        assertEquals("jdbc:postgresql://aws-1-ap-southeast-1.pooler.supabase.com:6543/postgres", cfg.getJdbcUrl());
        assertEquals("postgres.proj", cfg.getUsername());
        assertEquals("pa@ss", cfg.getPassword());
        assertEquals("require", cfg.getDataSourceProperties().getProperty("sslmode"));
        assertEquals("0", cfg.getDataSourceProperties().getProperty("prepareThreshold"));
    }

    @Test
    void keepsLocalhostWithoutForcedSslOrPoolerWorkaround() {
        HikariConfig cfg = PostgresDataSource.buildHikariConfig("postgres://dev:secret@localhost:5432/harness");

        assertEquals("jdbc:postgresql://localhost:5432/harness", cfg.getJdbcUrl());
        assertEquals("dev", cfg.getUsername());
        assertEquals("secret", cfg.getPassword());
        assertNull(cfg.getDataSourceProperties().getProperty("sslmode"));
        assertNull(cfg.getDataSourceProperties().getProperty("prepareThreshold"));
    }

    @Test
    void rejectsBlankUri() {
        assertThrows(IllegalArgumentException.class, () -> PostgresDataSource.buildHikariConfig("   "));
        assertThrows(IllegalArgumentException.class, () -> PostgresDataSource.buildHikariConfig(null));
    }
}

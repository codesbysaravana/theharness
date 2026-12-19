package com.agent.app.runs;

import com.agent.app.config.Config;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;

/**
 * HikariCP + Flyway factory for Supabase/Postgres connections, supporting {@code postgres://} and
 * {@code postgresql://} URIs as well as PgBouncer transaction poolers (port 6543 / {@code pooler}).
 */
public final class PostgresDataSource implements AutoCloseable {

    private final HikariDataSource dataSource;

    public PostgresDataSource(String rawUri) {
        this.dataSource = new HikariDataSource(buildHikariConfig(rawUri));
    }

    public DataSource dataSource() {
        return dataSource;
    }

    public void ensureSchema() {
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
    }

    @Override
    public void close() {
        if (!dataSource.isClosed()) {
            dataSource.close();
        }
    }

    static HikariConfig buildHikariConfig(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            throw new IllegalArgumentException("DATABASE_URI / SUPABASE_BACKEND_URI must not be blank");
        }
        String trimmed = rawUri.trim();
        HikariConfig config = new HikariConfig();
        config.setDriverClassName("org.postgresql.Driver");
        config.setConnectionTimeout(30_000L);
        config.setMaximumPoolSize(Config.getDatabasePoolSize());
        config.setPoolName("theharness-postgres");

        if (trimmed.startsWith("postgres://") || trimmed.startsWith("postgresql://")) {
            URI uri = URI.create(trimmed);
            String userInfo = uri.getRawUserInfo();
            if (userInfo != null && userInfo.contains(":")) {
                String[] parts = userInfo.split(":", 2);
                config.setUsername(URLDecoder.decode(parts[0], StandardCharsets.UTF_8));
                config.setPassword(URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
            }
            int port = uri.getPort() > 0 ? uri.getPort() : 5432;
            String path = uri.getPath();
            String query = uri.getQuery();
            String jdbcUrl = "jdbc:postgresql://" + uri.getHost() + ":" + port + path
                    + (query != null ? "?" + query : "");
            config.setJdbcUrl(jdbcUrl);
            if ((query == null || !query.contains("sslmode="))
                    && uri.getHost() != null
                    && !uri.getHost().equals("localhost")
                    && !uri.getHost().equals("127.0.0.1")) {
                config.addDataSourceProperty("sslmode", "require");
            }
            if ((uri.getHost() != null && uri.getHost().contains("pooler")) || port == 6543) {
                config.addDataSourceProperty("prepareThreshold", "0");
            }
        } else {
            config.setJdbcUrl(trimmed);
            if (trimmed.contains("pooler") || trimmed.contains(":6543")) {
                config.addDataSourceProperty("prepareThreshold", "0");
            }
        }
        return config;
    }
}

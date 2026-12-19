package com.agent.app.runs;

import com.agent.app.metrics.HarnessMetrics;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

import javax.sql.DataSource;

/**
 * Postgres-backed {@link RunLeaseStore} using {@code run_leases} row locks and monotonic epochs.
 */
public final class PostgresRunLeaseStore implements RunLeaseStore {

    private static final String CLAIM_LEASE_SQL = """
            INSERT INTO run_leases (run_id, owner_instance, epoch, lease_expires_at)
            VALUES (?, ?, GREATEST(1, ? + 1), ?)
            ON CONFLICT (run_id) DO UPDATE
                SET owner_instance = EXCLUDED.owner_instance,
                    epoch = GREATEST(run_leases.epoch, ?) + 1,
                    lease_expires_at = EXCLUDED.lease_expires_at
                WHERE run_leases.owner_instance IS NULL
                   OR run_leases.lease_expires_at < ?
            RETURNING epoch
            """;

    private static final String RENEW_LEASE_SQL = """
            UPDATE run_leases
            SET lease_expires_at = ?
            WHERE run_id = ? AND owner_instance = ? AND epoch = ? AND lease_expires_at >= ?
            """;

    private static final String RELEASE_LEASE_SQL = """
            UPDATE run_leases
            SET owner_instance = NULL,
                lease_expires_at = 0
            WHERE run_id = ? AND owner_instance = ? AND epoch = ?
            """;

    private final DataSource dataSource;
    private final Clock clock;

    public PostgresRunLeaseStore(DataSource dataSource, Clock clock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public long acquire(String runId, String instanceId, Duration ttl, long minEpochFloor) {
        long now = clock.millis();
        long expiresAt = now + Math.max(1L, ttl.toMillis());
        long floor = Math.max(0L, minEpochFloor);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(CLAIM_LEASE_SQL)) {
            ps.setString(1, runId);
            ps.setString(2, instanceId);
            ps.setLong(3, floor);
            ps.setLong(4, expiresAt);
            ps.setLong(5, floor);
            ps.setLong(6, now);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    HarnessMetrics.runLeaseConflict();
                    throw new LeaseConflictException("Run is already locked: " + runId);
                }
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to acquire Postgres lease for run: " + runId, e);
        }
    }

    @Override
    public boolean renew(String runId, String instanceId, long token, Duration ttl) {
        long now = clock.millis();
        long expiresAt = now + Math.max(1L, ttl.toMillis());
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(RENEW_LEASE_SQL)) {
            ps.setLong(1, expiresAt);
            ps.setString(2, runId);
            ps.setString(3, instanceId);
            ps.setLong(4, token);
            ps.setLong(5, now);
            boolean renewed = ps.executeUpdate() > 0;
            if (!renewed) {
                HarnessMetrics.runFenced();
            }
            return renewed;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to renew Postgres lease for run: " + runId, e);
        }
    }

    @Override
    public void release(String runId, String instanceId, long token) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(RELEASE_LEASE_SQL)) {
            ps.setString(1, runId);
            ps.setString(2, instanceId);
            ps.setLong(3, token);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("Failed to release Postgres lease for run " + runId + ": " + e.getMessage());
        }
    }
}

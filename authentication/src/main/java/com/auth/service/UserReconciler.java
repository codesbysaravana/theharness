package com.auth.service;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.auth.infrastructure.db.repository.PostgresUserRepository;
import com.auth.infrastructure.redis.repository.RedisSessionRepository;

/**
 * Ends sessions that belong to accounts which no longer exist.
 *
 * <p>Why this exists at all: a token is a signature over a user id and a session id, and the only
 * thing that can end it early is the session. Deleting an account through {@code DELETE /account}
 * revokes its sessions in the same breath, so that token is refused on the very next request. But an
 * account can also be deleted straight in Postgres (a row with {@code deleted_at} set), and nothing
 * in that database can reach into Redis. This sweep is the bridge: once per interval it takes the
 * user ids that still hold a session, asks Postgres which of them are gone in one query, and revokes
 * the rest.
 *
 * <p>What it costs: one Redis SCAN and one {@code SELECT ... WHERE id = ANY(...)} per interval, not
 * per request. What it does not do: put a database round trip in front of an API call. The price is
 * staleness, bounded by the interval (60 seconds by default): a token belonging to a row deleted
 * directly in the database keeps working for up to that long. A delete through the API has no such
 * window.
 */
public final class UserReconciler {

    /** What one pass did. Empty when nothing had a session, or when every session belonged to a live user. */
    public record Result(int usersChecked, List<UUID> revoked) {
        public int revokedCount() {
            return revoked.size();
        }
    }

    static final Duration DEFAULT_INTERVAL = Duration.ofSeconds(60);

    private final PostgresUserRepository userRepository;
    private final RedisSessionRepository sessionRepository;
    private final Duration interval;
    private final ScheduledExecutorService scheduler;
    private final java.util.concurrent.Executor dbExecutor;

    public UserReconciler(
            PostgresUserRepository userRepository,
            RedisSessionRepository sessionRepository,
            Duration interval
    ) {
        this.userRepository = userRepository;
        this.sessionRepository = sessionRepository;
        this.interval = interval;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "session-reconciler");
            thread.setDaemon(true);
            return thread;
        });
        this.dbExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "session-reconciler-db");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * The interval from {@code AUTH_RECONCILE_SECONDS}, 60 by default. {@code 0} turns the sweep off,
     * which leaves only the delete endpoint ending sessions immediately.
     */
    public static Duration intervalFromEnv() {
        String raw = System.getenv("AUTH_RECONCILE_SECONDS");
        if (raw == null || raw.isBlank()) {
            return DEFAULT_INTERVAL;
        }
        try {
            long seconds = Long.parseLong(raw.trim());
            if (seconds < 0) {
                throw new NumberFormatException("negative");
            }
            return Duration.ofSeconds(seconds);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("AUTH_RECONCILE_SECONDS must be a whole number of seconds, got: " + raw);
        }
    }

    /** Starts the sweep. A zero interval means it never runs. */
    public void start() {
        if (interval.isZero() || interval.isNegative()) {
            System.out.println("[reconciler] off (AUTH_RECONCILE_SECONDS=0)");
            return;
        }
        long millis = interval.toMillis();
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                Result result = runOnce().join();
                if (result.revokedCount() > 0) {
                    System.out.println("[reconciler] revoked sessions for " + result.revokedCount()
                            + " deleted account(s) out of " + result.usersChecked() + " with a session");
                }
            } catch (RuntimeException e) {
                // A failed pass is a pass that did nothing; the next one tries again. Taking the auth
                // service down because Postgres blinked would be worse than a minute of staleness.
                System.err.println("[reconciler] sweep failed: " + e.getMessage());
            }
        }, millis, millis, TimeUnit.MILLISECONDS);
        System.out.println("[reconciler] sweeping deleted accounts every " + interval.toSeconds() + "s");
    }

    public void close() {
        scheduler.shutdownNow();
        ((java.util.concurrent.ExecutorService) dbExecutor).shutdownNow();
    }

    /** One pass, for tests and for {@link #start()}. */
    public CompletableFuture<Result> runOnce() {
        return sessionRepository.usersWithSessions().thenCompose(userIds -> {
            if (userIds == null || userIds.isEmpty()) {
                return CompletableFuture.completedFuture(new Result(0, List.of()));
            }
            Set<UUID> ids = Set.copyOf(userIds);
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return userRepository.findExistingIds(ids);
                } catch (SQLException e) {
                    throw new CompletionException(e);
                }
            }, dbExecutor).thenCompose(existing -> {
                List<UUID> gone = new ArrayList<>();
                for (UUID id : ids) {
                    if (!existing.contains(id)) {
                        gone.add(id);
                    }
                }
                CompletableFuture<?>[] revocations = gone.stream()
                        .map(sessionRepository::revokeAllUserSessions)
                        .toArray(CompletableFuture[]::new);
                return CompletableFuture.allOf(revocations)
                        .thenApply(v -> new Result(ids.size(), List.copyOf(gone)));
            });
        });
    }
}

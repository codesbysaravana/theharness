package com.auth.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;

import com.auth.domain.Session;
import com.auth.handler.AuthHandler;
import com.auth.infrastructure.db.repository.PostgresUserRepository;
import com.auth.infrastructure.redis.repository.RedisSessionRepository;
import com.auth.service.AuthService;
import com.auth.service.JwtService;
import com.auth.service.UserReconciler;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;

/**
 * A token outlives the account it names unless something ends it. These tests take a real token
 * through /validate before and after the account is gone, by both ways an account can be deleted:
 * through the API, and straight in the database.
 */
class AccountDeletionTest {

    private static final String TEST_SECRET =
            "ukTxNEi1pMqaMhzinjA9WhWNLaw7nZVHuOja0oIO5Iu56oqStfOsTE+fHqBwKE/DbxzjQSejQIRUw06l6JHTFQ==";

    private final JwtService jwtService = new JwtService(TEST_SECRET, 24 * 60 * 60 * 1000L);

    @Test
    void tokenIssuedBeforeADeleteIsRefusedOnTheNextRequest() {
        InMemorySessions sessions = new InMemorySessions();
        InMemoryUsers users = new InMemoryUsers();
        UUID userId = users.addAccount("alice@example.com");
        String sid = sessions.create(userId);
        AuthService authService = new AuthService(users, sessions, null, jwtService);

        String token = jwtService.createToken("alice@example.com", Map.of(
                "userId", userId.toString(),
                "sid", sid
        ));

        FullHttpResponse before = validate(authService, token);
        try {
            assertEquals(HttpResponseStatus.OK, before.status());
            assertTrue(valid(before));
        } finally {
            before.release();
        }

        FullHttpResponse delete = dispatch(authService, HttpMethod.DELETE, "/account", "Bearer " + token, "");
        try {
            assertEquals(HttpResponseStatus.OK, delete.status());
        } finally {
            delete.release();
        }

        assertTrue(users.isDeleted(userId), "the account row should be marked deleted");
        assertTrue(sessions.sessions.isEmpty(), "every session of the account should be gone");

        FullHttpResponse after = validate(authService, token);
        try {
            assertEquals(HttpResponseStatus.UNAUTHORIZED, after.status());
            assertFalse(valid(after));
            JsonObject json = JsonParser.parseString(after.content().toString(CharsetUtil.UTF_8)).getAsJsonObject();
            assertEquals("Session expired or revoked", json.get("reason").getAsString());
        } finally {
            after.release();
        }
    }

    @Test
    void aRowDeletedStraightInTheDatabaseIsCaughtByTheSweep() {
        InMemorySessions sessions = new InMemorySessions();
        InMemoryUsers users = new InMemoryUsers();
        UUID userId = users.addAccount("bob@example.com");
        String sid = sessions.create(userId);
        AuthService authService = new AuthService(users, sessions, null, jwtService);
        UserReconciler reconciler = new UserReconciler(users, sessions, Duration.ofSeconds(60));

        String token = jwtService.createToken("bob@example.com", Map.of(
                "userId", userId.toString(),
                "sid", sid
        ));

        // The delete happens behind the service's back: the row is gone, the session is not.
        users.deleteDirectlyInDatabase(userId);

        FullHttpResponse stillWorks = validate(authService, token);
        try {
            assertEquals(HttpResponseStatus.OK, stillWorks.status(),
                    "without the sweep the token would keep working until it expires");
        } finally {
            stillWorks.release();
        }

        UserReconciler.Result result = reconciler.runOnce().join();
        reconciler.close();

        assertEquals(1, result.usersChecked());
        assertEquals(List.of(userId), result.revoked());

        FullHttpResponse after = validate(authService, token);
        try {
            assertEquals(HttpResponseStatus.UNAUTHORIZED, after.status());
            assertFalse(valid(after));
        } finally {
            after.release();
        }
    }

    @Test
    void theSweepLeavesALiveAccountAlone() {
        InMemorySessions sessions = new InMemorySessions();
        InMemoryUsers users = new InMemoryUsers();
        UUID userId = users.addAccount("carol@example.com");
        String sid = sessions.create(userId);
        AuthService authService = new AuthService(users, sessions, null, jwtService);
        UserReconciler reconciler = new UserReconciler(users, sessions, Duration.ofSeconds(60));

        String token = jwtService.createToken("carol@example.com", Map.of(
                "userId", userId.toString(),
                "sid", sid
        ));

        UserReconciler.Result result = reconciler.runOnce().join();
        reconciler.close();

        assertEquals(1, result.usersChecked());
        assertEquals(0, result.revokedCount());

        FullHttpResponse after = validate(authService, token);
        try {
            assertEquals(HttpResponseStatus.OK, after.status());
        } finally {
            after.release();
        }
    }

    @Test
    void deletingAnAccountWithoutATokenIsRefused() {
        InMemorySessions sessions = new InMemorySessions();
        InMemoryUsers users = new InMemoryUsers();
        users.addAccount("dave@example.com");
        AuthService authService = new AuthService(users, sessions, null, jwtService);

        FullHttpResponse res = dispatch(authService, HttpMethod.DELETE, "/account", null, "");
        try {
            assertEquals(HttpResponseStatus.UNAUTHORIZED, res.status());
        } finally {
            res.release();
        }
    }

    @Test
    void deletingAnAccountTwiceSaysItIsAlreadyGone() {
        InMemorySessions sessions = new InMemorySessions();
        InMemoryUsers users = new InMemoryUsers();
        UUID userId = users.addAccount("erin@example.com");
        String sid = sessions.create(userId);
        AuthService authService = new AuthService(users, sessions, null, jwtService);
        String token = jwtService.createToken("erin@example.com", Map.of(
                "userId", userId.toString(),
                "sid", sid
        ));

        authService.deleteAccount(userId).join();
        // The second call comes with the same now-dead token, so it cannot even get in.
        FullHttpResponse second = dispatch(authService, HttpMethod.DELETE, "/account", "Bearer " + token, "");
        try {
            assertEquals(HttpResponseStatus.UNAUTHORIZED, second.status());
        } finally {
            second.release();
        }
    }

    private static boolean valid(FullHttpResponse response) {
        JsonObject json = JsonParser.parseString(response.content().toString(CharsetUtil.UTF_8)).getAsJsonObject();
        return json.get("valid").getAsBoolean();
    }

    private FullHttpResponse validate(AuthService authService, String token) {
        return dispatch(authService, HttpMethod.GET, "/validate", "Bearer " + token, "");
    }

    private FullHttpResponse dispatch(
            AuthService authService,
            HttpMethod method,
            String path,
            String authHeader,
            String body
    ) {
        EmbeddedChannel channel = new EmbeddedChannel(new AuthHandler(authService));
        FullHttpRequest req = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                method,
                path,
                Unpooled.copiedBuffer(body, CharsetUtil.UTF_8)
        );
        if (authHeader != null) {
            req.headers().set(HttpHeaderNames.AUTHORIZATION, authHeader);
        }
        channel.writeInbound(req);
        return awaitResponse(channel);
    }

    /**
     * /account goes through the blocking executor, so its answer lands on another thread. Read until
     * it does, the way a real caller waits on the socket.
     */
    private static FullHttpResponse awaitResponse(EmbeddedChannel channel) {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            channel.runPendingTasks();
            FullHttpResponse response = channel.readOutbound();
            if (response != null) {
                return response;
            }
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private static class InMemorySessions extends RedisSessionRepository {
        final Map<String, Session> sessions = new ConcurrentHashMap<>();

        InMemorySessions() {
            super(null);
        }

        String create(UUID userId) {
            String sid = "sid-" + UUID.randomUUID();
            Instant now = Instant.now();
            sessions.put(sid, new Session(sid, userId, now, now, now.plus(Duration.ofDays(7))));
            return sid;
        }

        @Override
        public CompletableFuture<Optional<Session>> getSession(String sid, Duration idleTTL) {
            return CompletableFuture.completedFuture(Optional.ofNullable(sessions.get(sid)));
        }

        @Override
        public CompletableFuture<Void> deleteSession(String sid) {
            sessions.remove(sid);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> revokeAllUserSessions(UUID userId) {
            sessions.values().removeIf(session -> session.userId().equals(userId));
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Set<UUID>> usersWithSessions() {
            Set<UUID> ids = new HashSet<>();
            for (Session session : sessions.values()) {
                ids.add(session.userId());
            }
            return CompletableFuture.completedFuture(ids);
        }
    }

    private static class InMemoryUsers extends PostgresUserRepository {
        private final Map<UUID, String> emails = new ConcurrentHashMap<>();
        private final Set<UUID> deleted = ConcurrentHashMap.newKeySet();

        UUID addAccount(String email) {
            UUID id = UUID.randomUUID();
            emails.put(id, email);
            return id;
        }

        boolean isDeleted(UUID userId) {
            return deleted.contains(userId);
        }

        /** What a {@code UPDATE users SET deleted_at = now()} run in a SQL console looks like from here. */
        void deleteDirectlyInDatabase(UUID userId) {
            deleted.add(userId);
        }

        @Override
        public boolean deleteById(UUID userId) {
            if (!emails.containsKey(userId) || deleted.contains(userId)) {
                return false;
            }
            deleted.add(userId);
            return true;
        }

        @Override
        public Optional<com.auth.domain.User> findById(UUID userId) {
            if (!emails.containsKey(userId) || deleted.contains(userId)) {
                return Optional.empty();
            }
            return Optional.of(new com.auth.domain.User(
                    userId, "user", emails.get(userId), "hash", null, Instant.now(), Instant.now(), null));
        }

        @Override
        public Set<UUID> findExistingIds(Collection<UUID> userIds) {
            Set<UUID> existing = new HashSet<>();
            for (UUID id : userIds) {
                if (emails.containsKey(id) && !deleted.contains(id)) {
                    existing.add(id);
                }
            }
            return existing;
        }
    }
}

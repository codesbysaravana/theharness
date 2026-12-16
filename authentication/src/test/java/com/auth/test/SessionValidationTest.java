package com.auth.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.auth.domain.Session;
import com.auth.dto.AuthResponse;
import com.auth.dto.LoginRequest;
import com.auth.handler.AuthHandler;
import com.auth.infrastructure.redis.repository.RedisSessionRepository;
import com.auth.service.AuthService;
import com.auth.service.JwtService;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.lettuce.core.RedisException;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.cookie.ClientCookieDecoder;
import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.util.CharsetUtil;

class SessionValidationTest {

    private static final String TEST_SECRET =
            "ukTxNEi1pMqaMhzinjA9WhWNLaw7nZVHuOja0oIO5Iu56oqStfOsTE+fHqBwKE/DbxzjQSejQIRUw06l6JHTFQ==";

    private final JwtService jwtService = new JwtService(TEST_SECRET, 3600_000L);

    @Test
    void getAndPostValidateReturnSamePayloadWithZeroPostgresUsage() {
        InMemoryRedisSessionRepository redisRepo = new InMemoryRedisSessionRepository();
        UUID userId = UUID.randomUUID();
        String sid = "sid-active-1";
        Instant now = Instant.now();
        redisRepo.sessions.put(sid, new Session(sid, userId, now, now, now.plus(Duration.ofDays(7))));

        String token = jwtService.createToken("alice@example.com", Map.of(
                "userId", userId.toString(),
                "sid", sid
        ));

        // Null PostgresUserRepository and PasswordService proves /validate never touches DB or Argon2
        AuthService authService = new AuthService(null, redisRepo, null, jwtService);

        FullHttpResponse getRes = dispatch(authService, HttpMethod.GET, "/validate", "Bearer " + token, "");
        FullHttpResponse postHeaderRes = dispatch(authService, HttpMethod.POST, "/validate", "Bearer " + token, "");
        FullHttpResponse postBodyRes = dispatch(authService, HttpMethod.POST, "/validate", null, "{\"token\":\"" + token + "\"}");

        try {
            String getBody = getRes.content().toString(CharsetUtil.UTF_8);
            String postHeaderBody = postHeaderRes.content().toString(CharsetUtil.UTF_8);
            String postBodyJson = postBodyRes.content().toString(CharsetUtil.UTF_8);

            assertEquals(HttpResponseStatus.OK, getRes.status());
            assertEquals(HttpResponseStatus.OK, postHeaderRes.status());
            assertEquals(HttpResponseStatus.OK, postBodyRes.status());
            assertEquals(getBody, postHeaderBody);
            assertEquals(getBody, postBodyJson);

            JsonObject json = JsonParser.parseString(getBody).getAsJsonObject();
            assertTrue(json.get("valid").getAsBoolean());
            assertEquals(userId.toString(), json.get("userId").getAsString());
            assertEquals("alice@example.com", json.get("email").getAsString());
            assertEquals(sid, json.get("sid").getAsString());
            assertNotNull(Instant.parse(json.get("expiresAt").getAsString()));
            assertFalse(json.has("reason"));

            assertEquals(userId.toString(), getRes.headers().get("X-User-Id"));
            assertEquals("alice@example.com", getRes.headers().get("X-User-Email"));
            assertEquals(sid, getRes.headers().get("X-Session-Id"));
        } finally {
            getRes.release();
            postHeaderRes.release();
            postBodyRes.release();
        }
    }

    @Test
    void forgedTokenIsRejectedWithoutHittingRedis() {
        InMemoryRedisSessionRepository redisRepo = new InMemoryRedisSessionRepository();
        AuthService authService = new AuthService(null, redisRepo, null, jwtService);

        JwtService otherSigner = new JwtService(
                "another-completely-different-32-byte-secret-key-for-testing-forged-jwt", 3600_000L);
        String forged = otherSigner.createToken("alice@example.com", Map.of(
                "userId", UUID.randomUUID().toString(),
                "sid", "sid-forged"
        ));

        FullHttpResponse res = dispatch(authService, HttpMethod.GET, "/validate", "Bearer " + forged, "");
        try {
            assertEquals(HttpResponseStatus.UNAUTHORIZED, res.status());
            assertEquals(0, redisRepo.getCalls.get());
            JsonObject json = JsonParser.parseString(res.content().toString(CharsetUtil.UTF_8)).getAsJsonObject();
            assertFalse(json.get("valid").getAsBoolean());
            assertEquals("Invalid or expired token", json.get("reason").getAsString());
        } finally {
            res.release();
        }
    }

    @Test
    void loggedOutSessionIsRejectedEvenWhenJwtIsValid() {
        InMemoryRedisSessionRepository redisRepo = new InMemoryRedisSessionRepository();
        AuthService authService = new AuthService(null, redisRepo, null, jwtService);

        String token = jwtService.createToken("alice@example.com", Map.of(
                "userId", UUID.randomUUID().toString(),
                "sid", "sid-logged-out"
        ));

        FullHttpResponse res = dispatch(authService, HttpMethod.POST, "/validate", "Bearer " + token, "");
        try {
            assertEquals(HttpResponseStatus.UNAUTHORIZED, res.status());
            assertEquals(1, redisRepo.getCalls.get());
            JsonObject json = JsonParser.parseString(res.content().toString(CharsetUtil.UTF_8)).getAsJsonObject();
            assertFalse(json.get("valid").getAsBoolean());
            assertEquals("Session expired or revoked", json.get("reason").getAsString());
        } finally {
            res.release();
        }
    }

    @Test
    void missingTokenReturns401WithValidFalse() {
        AuthService authService = new AuthService(null, new InMemoryRedisSessionRepository(), null, jwtService);
        FullHttpResponse res = dispatch(authService, HttpMethod.GET, "/validate", null, "");
        try {
            assertEquals(HttpResponseStatus.UNAUTHORIZED, res.status());
            JsonObject json = JsonParser.parseString(res.content().toString(CharsetUtil.UTF_8)).getAsJsonObject();
            assertFalse(json.get("valid").getAsBoolean());
            assertEquals("Bearer token required", json.get("reason").getAsString());
        } finally {
            res.release();
        }
    }

    @Test
    void redisFailureFailsClosedWith503() {
        RedisSessionRepository failingRepo = new InMemoryRedisSessionRepository() {
            @Override
            public CompletableFuture<Optional<Session>> getSession(String sid, Duration idleTTL) {
                return CompletableFuture.failedFuture(new RedisException("Redis connection refused"));
            }
        };
        AuthService authService = new AuthService(null, failingRepo, null, jwtService);

        String token = jwtService.createToken("alice@example.com", Map.of(
                "userId", UUID.randomUUID().toString(),
                "sid", "sid-1"
        ));

        FullHttpResponse res = dispatch(authService, HttpMethod.GET, "/validate", "Bearer " + token, "");
        try {
            assertEquals(HttpResponseStatus.SERVICE_UNAVAILABLE, res.status());
        } finally {
            res.release();
        }
    }

    @Test
    void loginSetsHttpOnlyRefreshCookieRefreshRotatesAndLogoutClearsCookie() {
        StringBuilder loggedOutRt = new StringBuilder();
        AuthService authService = new AuthService(null, new InMemoryRedisSessionRepository(), null, jwtService) {
            @Override
            public CompletableFuture<AuthResponse> login(LoginRequest req) {
                return CompletableFuture.completedFuture(new AuthResponse("at-1", "sid1.secret1", 3600));
            }

            @Override
            public CompletableFuture<AuthResponse> refreshTokens(String presentedRt) {
                assertEquals("sid1.secret1", presentedRt);
                return CompletableFuture.completedFuture(new AuthResponse("at-2", "sid1.secret2", 3600));
            }

            @Override
            public CompletableFuture<Void> logoutByRefreshToken(String refreshToken) {
                loggedOutRt.append(refreshToken);
                return CompletableFuture.completedFuture(null);
            }
        };

        FullHttpResponse loginRes = dispatch(
                authService, HttpMethod.POST, "/login", null, "{\"email\":\"a@b.com\",\"password\":\"pw\"}");
        try {
            assertEquals(HttpResponseStatus.OK, loginRes.status());
            JsonObject body = JsonParser.parseString(loginRes.content().toString(CharsetUtil.UTF_8)).getAsJsonObject();
            assertEquals("at-1", body.get("token").getAsString());
            assertFalse(body.has("refreshToken"));

            String setCookie = loginRes.headers().get(HttpHeaderNames.SET_COOKIE);
            Cookie cookie = ClientCookieDecoder.STRICT.decode(setCookie);
            assertEquals("rt", cookie.name());
            assertEquals("sid1.secret1", cookie.value());
            assertTrue(cookie.isHttpOnly());
            assertEquals("/", cookie.path());
        } finally {
            loginRes.release();
        }

        FullHttpResponse refreshRes = dispatchWithCookie(authService, HttpMethod.POST, "/refresh", "rt=sid1.secret1");
        try {
            assertEquals(HttpResponseStatus.OK, refreshRes.status());
            JsonObject body = JsonParser.parseString(refreshRes.content().toString(CharsetUtil.UTF_8)).getAsJsonObject();
            assertEquals("at-2", body.get("token").getAsString());
            assertFalse(body.has("refreshToken"));

            Cookie rotated = ClientCookieDecoder.STRICT.decode(refreshRes.headers().get(HttpHeaderNames.SET_COOKIE));
            assertEquals("sid1.secret2", rotated.value());
            assertTrue(rotated.isHttpOnly());
        } finally {
            refreshRes.release();
        }

        FullHttpResponse logoutRes = dispatchWithCookie(authService, HttpMethod.POST, "/logout", "rt=sid1.secret2");
        try {
            assertEquals(HttpResponseStatus.OK, logoutRes.status());
            assertEquals("sid1.secret2", loggedOutRt.toString());
            Cookie cleared = ClientCookieDecoder.STRICT.decode(logoutRes.headers().get(HttpHeaderNames.SET_COOKIE));
            assertEquals(0, cleared.maxAge());
            assertTrue(cleared.isHttpOnly());
        } finally {
            logoutRes.release();
        }
    }

    @Test
    void malformedAndWrongTypedBodiesAreBadRequestsWithoutServerDetail() {
        AuthService neverReached = new AuthService(null, null, null, null);
        String[] bodies = {"{\"email\":", "{\"email\":12345,\"password\":{}}"};
        for (String body : bodies) {
            FullHttpResponse res = dispatch(neverReached, HttpMethod.POST, "/login", null, body);
            try {
                assertEquals(HttpResponseStatus.BAD_REQUEST, res.status());
                String text = res.content().toString(CharsetUtil.UTF_8);
                assertFalse(text.contains("Exception"), text);
                assertFalse(text.contains("java."), text);
                assertFalse(text.contains("$."), text);
            } finally {
                res.release();
            }
        }
    }

    @Test
    void unexpectedFailuresComeBackAsAPlainFiveHundred() {
        AuthService exploding = new AuthService(null, null, null, null) {
            @Override
            public CompletableFuture<AuthResponse> login(LoginRequest req) {
                throw new IllegalStateException("java.lang.NullPointerException at Parser.parse");
            }
        };
        FullHttpResponse res = dispatch(exploding, HttpMethod.POST, "/login", null,
                "{\"email\":\"a@b.com\",\"password\":\"pw\"}");
        try {
            assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, res.status());
            String text = res.content().toString(CharsetUtil.UTF_8);
            assertFalse(text.contains("NullPointerException"), text);
            assertEquals("{\"error\": \"Internal server error\"}", text);
        } finally {
            res.release();
        }
    }

    private FullHttpResponse dispatchWithCookie(
            AuthService authService,
            HttpMethod method,
            String path,
            String cookieHeader
    ) {
        EmbeddedChannel channel = new EmbeddedChannel(new AuthHandler(authService));
        FullHttpRequest req = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, path);
        if (cookieHeader != null) {
            req.headers().set(HttpHeaderNames.COOKIE, cookieHeader);
        }
        channel.writeInbound(req);
        channel.runPendingTasks();
        return channel.readOutbound();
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
        channel.runPendingTasks();
        return channel.readOutbound();
    }

    private static class InMemoryRedisSessionRepository extends RedisSessionRepository {
        final Map<String, Session> sessions = new ConcurrentHashMap<>();
        final AtomicInteger getCalls = new AtomicInteger(0);

        InMemoryRedisSessionRepository() {
            super(null);
        }

        @Override
        public CompletableFuture<Optional<Session>> getSession(String sid, Duration idleTTL) {
            getCalls.incrementAndGet();
            return CompletableFuture.completedFuture(Optional.ofNullable(sessions.get(sid)));
        }
    }
}

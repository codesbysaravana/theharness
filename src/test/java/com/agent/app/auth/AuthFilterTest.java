package com.agent.app.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.auth.AuthVerifier.AuthPrincipal;
import com.agent.app.handlers.OpenaiHandler;
import com.agent.app.router.DispatcherHandler;
import com.agent.app.router.Router;
import com.agent.app.runs.FileRunStore;
import com.agent.app.services.LLMService;
import com.agent.app.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AuthFilterTest {

    private static final String TEST_SECRET =
            "ukTxNEi1pMqaMhzinjA9WhWNLaw7nZVHuOja0oIO5Iu56oqStfOsTE+fHqBwKE/DbxzjQSejQIRUw06l6JHTFQ==";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void failsClosedWhenJwtSecretIsMissingOrTooShort() {
        assertThrows(IllegalStateException.class, () -> new AuthVerifier(null, "http://localhost:8081"));
        assertThrows(IllegalStateException.class, () -> new AuthVerifier("   ", "http://localhost:8081"));
        assertThrows(IllegalStateException.class, () -> new AuthVerifier("short-secret", "http://localhost:8081"));
    }

    @Test
    void rejectsMissingForgedAndExpiredTokensBeforeHandlerRuns() throws Exception {
        AtomicInteger validateCalls = new AtomicInteger(0);
        AtomicInteger handlerCalls = new AtomicInteger(0);

        HttpServer authServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        authServer.createContext("/validate", ex -> {
            validateCalls.incrementAndGet();
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        authServer.start();

        try {
            URI validateUri = URI.create("http://127.0.0.1:" + authServer.getAddress().getPort() + "/validate");
            AuthVerifier verifier = new AuthVerifier(TEST_SECRET, validateUri, HttpClient.newHttpClient(), Duration.ZERO);

            Router router = new Router();
            router.addRoute(HttpMethod.GET, "/health", (ctx, req) -> {
                byte[] bytes = "{\"status\":\"ok\"}".getBytes(CharsetUtil.UTF_8);
                FullHttpResponse res = new DefaultFullHttpResponse(
                        HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.wrappedBuffer(bytes));
                ctx.writeAndFlush(res);
            });
            router.addRoute(HttpMethod.GET, "/runs", AuthFilter.requireAuth(verifier, (ctx, req) -> {
                handlerCalls.incrementAndGet();
                ctx.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
            }));

            // /health remains open
            FullHttpResponse healthRes = dispatch(router, HttpMethod.GET, "/health", null, "");
            try {
                assertEquals(HttpResponseStatus.OK, healthRes.status());
            } finally {
                healthRes.release();
            }

            // Missing header -> 401
            FullHttpResponse missingRes = dispatch(router, HttpMethod.GET, "/runs", null, "");
            try {
                assertEquals(HttpResponseStatus.UNAUTHORIZED, missingRes.status());
            } finally {
                missingRes.release();
            }

            // Forged token -> 401 before calling /validate
            String forged = createJwt("wrong-secret-with-more-than-32-bytes-here", "user-1", "sid-1",
                    Instant.now().plusSeconds(300).getEpochSecond());
            FullHttpResponse forgedRes = dispatch(router, HttpMethod.GET, "/runs", "Bearer " + forged, "");
            try {
                assertEquals(HttpResponseStatus.UNAUTHORIZED, forgedRes.status());
            } finally {
                forgedRes.release();
            }

            // Expired token -> 401 before calling /validate
            String expired = createJwt(TEST_SECRET, "user-1", "sid-1",
                    Instant.now().minusSeconds(10).getEpochSecond());
            FullHttpResponse expiredRes = dispatch(router, HttpMethod.GET, "/runs", "Bearer " + expired, "");
            try {
                assertEquals(HttpResponseStatus.UNAUTHORIZED, expiredRes.status());
            } finally {
                expiredRes.release();
            }

            assertEquals(0, validateCalls.get());
            assertEquals(0, handlerCalls.get());
        } finally {
            authServer.stop(0);
        }
    }

    @Test
    void validTokenCallsValidateSetsUserIdOnRunRecordAndCachesSid(@TempDir Path tempDir) throws Exception {
        AtomicInteger validateCalls = new AtomicInteger(0);
        HttpServer authServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        authServer.createContext("/validate", ex -> {
            validateCalls.incrementAndGet();
            byte[] body = "{\"valid\":true,\"userId\":\"user-99\",\"sid\":\"sid-99\",\"email\":\"a@b.com\"}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        authServer.start();

        try {
            URI validateUri = URI.create("http://127.0.0.1:" + authServer.getAddress().getPort() + "/validate");
            AuthVerifier verifier = new AuthVerifier(
                    TEST_SECRET, validateUri, HttpClient.newHttpClient(), Duration.ofSeconds(30));

            FileRunStore runStore = new FileRunStore(tempDir);
            LLMService llmService = new LLMService(null, "test-key", new ToolRegistry(), runStore) {
                @Override
                protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                    return MAPPER.readTree("""
                            {
                              "id": "resp_1",
                              "output": [
                                { "type": "message", "content": [ { "type": "output_text", "text": "hi owner" } ] }
                              ]
                            }
                            """);
                }
            };

            Router router = new Router();
            OpenaiHandler handler = new OpenaiHandler(llmService);
            router.addRoute(HttpMethod.POST, "/chat", AuthFilter.requireAuth(verifier, handler));
            router.addRoute(HttpMethod.GET, "/runs", AuthFilter.requireAuth(verifier, handler::listRuns));

            String token = createJwt(TEST_SECRET, "user-99", "sid-99", Instant.now().plusSeconds(300).getEpochSecond());

            FullHttpResponse chatRes = dispatch(router, HttpMethod.POST, "/chat", "Bearer " + token, "{\"prompt\":\"hello\"}");
            String runId;
            try {
                assertEquals(HttpResponseStatus.OK, chatRes.status());
                JsonNode chatJson = MAPPER.readTree(chatRes.content().toString(CharsetUtil.UTF_8));
                runId = chatJson.path("run_id").asText();
                assertEquals("hi owner", chatJson.path("response").asText());
                assertEquals("user-99", runStore.load(runId).orElseThrow().userId);
            } finally {
                chatRes.release();
            }

            // Second call with same sid within 30s hits cache rather than /validate again
            FullHttpResponse runsRes = dispatch(router, HttpMethod.GET, "/runs", "Bearer " + token, "");
            try {
                assertEquals(HttpResponseStatus.OK, runsRes.status());
                JsonNode runs = MAPPER.readTree(runsRes.content().toString(CharsetUtil.UTF_8)).path("runs");
                assertEquals(1, runs.size());
                assertEquals("user-99", runs.get(0).path("user_id").asText());
            } finally {
                runsRes.release();
            }

            assertEquals(1, validateCalls.get());
        } finally {
            authServer.stop(0);
        }
    }

    @Test
    void revokedSessionAndUnreachableAuthFailClosed() throws Exception {
        HttpServer revokedServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        revokedServer.createContext("/validate", ex -> {
            byte[] body = "{\"valid\":false,\"reason\":\"Session expired or revoked\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(401, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        revokedServer.start();

        String token = createJwt(TEST_SECRET, "user-1", "sid-revoked", Instant.now().plusSeconds(300).getEpochSecond());
        AtomicInteger handlerCalls = new AtomicInteger(0);

        try {
            URI validateUri = URI.create("http://127.0.0.1:" + revokedServer.getAddress().getPort() + "/validate");
            AuthVerifier verifier = new AuthVerifier(TEST_SECRET, validateUri, HttpClient.newHttpClient(), Duration.ZERO);

            Router router = new Router();
            router.addRoute(HttpMethod.POST, "/resume", AuthFilter.requireAuth(verifier, (ctx, req) -> {
                handlerCalls.incrementAndGet();
                ctx.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
            }));

            FullHttpResponse revokedRes = dispatch(router, HttpMethod.POST, "/resume", "Bearer " + token, "{\"run_id\":\"r1\"}");
            try {
                assertEquals(HttpResponseStatus.UNAUTHORIZED, revokedRes.status());
            } finally {
                revokedRes.release();
            }
        } finally {
            revokedServer.stop(0);
        }

        // Now auth server is stopped -> unreachable -> must fail closed with 503
        URI deadUri = URI.create("http://127.0.0.1:" + revokedServer.getAddress().getPort() + "/validate");
        AuthVerifier deadVerifier = new AuthVerifier(TEST_SECRET, deadUri, HttpClient.newHttpClient(), Duration.ZERO);
        Router deadRouter = new Router();
        deadRouter.addRoute(HttpMethod.GET, "/runs", AuthFilter.requireAuth(deadVerifier, (ctx, req) -> {
            handlerCalls.incrementAndGet();
            ctx.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
        }));

        FullHttpResponse deadRes = dispatch(deadRouter, HttpMethod.GET, "/runs", "Bearer " + token, "");
        try {
            assertEquals(HttpResponseStatus.SERVICE_UNAVAILABLE, deadRes.status());
        } finally {
            deadRes.release();
        }
        assertEquals(0, handlerCalls.get());
    }

    private FullHttpResponse dispatch(Router router, HttpMethod method, String path, String authHeader, String body) {
        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router));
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
        long deadline = System.currentTimeMillis() + 5000;
        FullHttpResponse out = null;
        while (out == null && System.currentTimeMillis() < deadline) {
            channel.runPendingTasks();
            out = channel.readOutbound();
            if (out == null) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        assertTrue(out != null, "Expected outbound response");
        return out;
    }

    private static String createJwt(String secret, String userId, String sid, long expEpochSeconds) throws Exception {
        String headerJson = "{\"alg\":\"HS512\",\"typ\":\"JWT\"}";
        String payloadJson = String.format(
                "{\"sub\":\"user@example.com\",\"userId\":\"%s\",\"sid\":\"%s\",\"exp\":%d}",
                userId, sid, expEpochSeconds);
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        String header = enc.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8));
        String payload = enc.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;

        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
        String sig = enc.encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
        return signingInput + "." + sig;
    }
}

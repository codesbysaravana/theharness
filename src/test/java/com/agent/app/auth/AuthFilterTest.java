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
            AuthVerifier verifier = new AuthVerifier(TEST_SECRET, validateUri, HttpClient.newHttpClient());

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
    void validTokenCallsValidateOnEveryRequestAndSetsUserIdOnRunRecord(@TempDir Path tempDir) throws Exception {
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
                    TEST_SECRET, validateUri, HttpClient.newHttpClient());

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

            // Second call with the same sid still asks /validate: nothing is cached any more
            FullHttpResponse runsRes = dispatch(router, HttpMethod.GET, "/runs", "Bearer " + token, "");
            try {
                assertEquals(HttpResponseStatus.OK, runsRes.status());
                JsonNode runs = MAPPER.readTree(runsRes.content().toString(CharsetUtil.UTF_8)).path("runs");
                assertEquals(1, runs.size());
                assertEquals("user-99", runs.get(0).path("user_id").asText());
            } finally {
                runsRes.release();
            }

            assertEquals(2, validateCalls.get());
        } finally {
            authServer.stop(0);
        }
    }

    @Test
    void revokedSessionStopsWorkingOnTheVeryNextRequest() throws Exception {
        AtomicInteger validateCalls = new AtomicInteger(0);
        AtomicInteger handlerCalls = new AtomicInteger(0);

        HttpServer authServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        authServer.createContext("/validate", ex -> {
            // Alive on the first call, revoked (logged out) from then on.
            if (validateCalls.incrementAndGet() == 1) {
                byte[] body = "{\"valid\":true,\"userId\":\"user-77\",\"sid\":\"sid-77\",\"email\":\"a@b.com\"}"
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
            } else {
                byte[] body = "{\"valid\":false,\"reason\":\"Session expired or revoked\"}"
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(401, body.length);
                ex.getResponseBody().write(body);
            }
            ex.close();
        });
        authServer.start();

        try {
            URI validateUri = URI.create("http://127.0.0.1:" + authServer.getAddress().getPort() + "/validate");
            AuthVerifier verifier = new AuthVerifier(TEST_SECRET, validateUri, HttpClient.newHttpClient());

            Router router = new Router();
            router.addRoute(HttpMethod.GET, "/runs", AuthFilter.requireAuth(verifier, (ctx, req) -> {
                handlerCalls.incrementAndGet();
                ctx.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
            }));

            String token = createJwt(TEST_SECRET, "user-77", "sid-77", Instant.now().plusSeconds(300).getEpochSecond());

            FullHttpResponse first = dispatch(router, HttpMethod.GET, "/runs", "Bearer " + token, "");
            try {
                assertEquals(HttpResponseStatus.OK, first.status());
            } finally {
                first.release();
            }

            // The user logs out here; the same token must be refused on the next request, not
            // 30 seconds later.
            FullHttpResponse second = dispatch(router, HttpMethod.GET, "/runs", "Bearer " + token, "");
            try {
                assertEquals(HttpResponseStatus.UNAUTHORIZED, second.status());
            } finally {
                second.release();
            }

            assertEquals(1, handlerCalls.get());
            assertEquals(2, validateCalls.get());
        } finally {
            authServer.stop(0);
        }
    }

    @Test
    void enforcesUserOwnershipOnListGetByIdAndResume(@TempDir Path tempDir) throws Exception {
        HttpServer authServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        authServer.createContext("/validate", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            String raw = auth.substring(7);
            String payloadJson = new String(Base64.getUrlDecoder().decode(raw.split("\\.")[1]), StandardCharsets.UTF_8);
            JsonNode claims = MAPPER.readTree(payloadJson);
            String uid = claims.path("userId").asText();
            String sid = claims.path("sid").asText();
            byte[] bytes = String.format("{\"valid\":true,\"userId\":\"%s\",\"sid\":\"%s\"}", uid, sid)
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        authServer.start();

        String tokenA = createJwt(TEST_SECRET, "user-a", "sid-a", Instant.now().plusSeconds(300).getEpochSecond());
        String tokenB = createJwt(TEST_SECRET, "user-b", "sid-b", Instant.now().plusSeconds(300).getEpochSecond());
        try {

            URI validateUri = URI.create("http://127.0.0.1:" + authServer.getAddress().getPort() + "/validate");
            AuthVerifier verifier = new AuthVerifier(
                    TEST_SECRET, validateUri, HttpClient.newHttpClient());

            FileRunStore runStore = new FileRunStore(tempDir);
            com.agent.app.runs.RunRecord runA = new com.agent.app.runs.RunRecord("run-a", "user a prompt");
            runA.userId = "user-a";
            runA.containerId = "cid-a";
            runA.step = 1;
            runA.status = com.agent.app.runs.RunStatus.FAILED;
            runA.currentToolCalls = java.util.List.of(
                    new com.agent.app.runs.RunRecord.ToolCall(
                            "call_1", "run_command", "{\"command\":\"ls\"}",
                            com.agent.app.runs.RunRecord.ToolCallStatus.COMPLETED, "exit_code: 0")
            );
            runStore.save(runA);

            com.agent.app.runs.RunRecord runB = new com.agent.app.runs.RunRecord("run-b", "user b prompt");
            runB.userId = "user-b";
            runB.status = com.agent.app.runs.RunStatus.COMPLETED;
            runB.finalResponse = "b done";
            runStore.save(runB);

            AtomicInteger openAiCalls = new AtomicInteger(0);
            LLMService llmService = new LLMService(null, "test-key", new ToolRegistry(), runStore) {
                @Override
                protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                    openAiCalls.incrementAndGet();
                    return MAPPER.readTree("""
                            {
                              "id": "resp_resumed",
                              "output": [
                                { "type": "message", "content": [ { "type": "output_text", "text": "a resumed" } ] }
                              ]
                            }
                            """);
                }
            };

            Router router = new Router();
            OpenaiHandler handler = new OpenaiHandler(llmService);
            router.addRoute(HttpMethod.GET, "/runs", AuthFilter.requireAuth(verifier, handler::listRuns));
            router.addRoute(HttpMethod.GET, "/runs/{id}", AuthFilter.requireAuth(verifier, handler::getRun));
            router.addRoute(HttpMethod.GET, "/runs/{id}/events", AuthFilter.requireAuth(verifier, handler::streamRunEvents));
            router.addRoute(HttpMethod.POST, "/resume", AuthFilter.requireAuth(verifier, handler::resume));

            // User A sees only run-a
            FullHttpResponse listARes = dispatch(router, HttpMethod.GET, "/runs", "Bearer " + tokenA, "");
            try {
                assertEquals(HttpResponseStatus.OK, listARes.status());
                JsonNode runsA = MAPPER.readTree(listARes.content().toString(CharsetUtil.UTF_8)).path("runs");
                assertEquals(1, runsA.size());
                assertEquals("run-a", runsA.get(0).path("run_id").asText());
            } finally {
                listARes.release();
            }

            // User B sees only run-b
            FullHttpResponse listBRes = dispatch(router, HttpMethod.GET, "/runs", "Bearer " + tokenB, "");
            try {
                assertEquals(HttpResponseStatus.OK, listBRes.status());
                JsonNode runsB = MAPPER.readTree(listBRes.content().toString(CharsetUtil.UTF_8)).path("runs");
                assertEquals(1, runsB.size());
                assertEquals("run-b", runsB.get(0).path("run_id").asText());
            } finally {
                listBRes.release();
            }

            // User A can GET /runs/run-a with full details
            FullHttpResponse getOwnRes = dispatch(router, HttpMethod.GET, "/runs/run-a", "Bearer " + tokenA, "");
            try {
                assertEquals(HttpResponseStatus.OK, getOwnRes.status());
                JsonNode detail = MAPPER.readTree(getOwnRes.content().toString(CharsetUtil.UTF_8));
                assertEquals("run-a", detail.path("run_id").asText());
                assertEquals("user-a", detail.path("user_id").asText());
                assertEquals("cid-a", detail.path("container_id").asText());
                assertEquals("user a prompt", detail.path("prompt").asText());
                assertEquals(1, detail.path("current_tool_calls").size());
            } finally {
                getOwnRes.release();
            }

            // User B gets 403 on GET /runs/run-a and GET /runs/run-a/events
            FullHttpResponse getOtherRes = dispatch(router, HttpMethod.GET, "/runs/run-a", "Bearer " + tokenB, "");
            try {
                assertEquals(HttpResponseStatus.FORBIDDEN, getOtherRes.status());
            } finally {
                getOtherRes.release();
            }

            FullHttpResponse sseOtherRes = dispatch(router, HttpMethod.GET, "/runs/run-a/events", "Bearer " + tokenB, "");
            try {
                assertEquals(HttpResponseStatus.FORBIDDEN, sseOtherRes.status());
            } finally {
                sseOtherRes.release();
            }

            // Unknown id -> 404
            FullHttpResponse missingRes = dispatch(router, HttpMethod.GET, "/runs/nonexistent", "Bearer " + tokenA, "");
            try {
                assertEquals(HttpResponseStatus.NOT_FOUND, missingRes.status());
            } finally {
                missingRes.release();
            }

            // User B gets 403 on POST /resume for run-a without touching OpenAI
            FullHttpResponse resumeOtherRes = dispatch(router, HttpMethod.POST, "/resume", "Bearer " + tokenB, "{\"run_id\":\"run-a\"}");
            try {
                assertEquals(HttpResponseStatus.FORBIDDEN, resumeOtherRes.status());
                assertEquals(0, openAiCalls.get());
            } finally {
                resumeOtherRes.release();
            }

            // User A can POST /resume for run-a
            FullHttpResponse resumeOwnRes = dispatch(router, HttpMethod.POST, "/resume", "Bearer " + tokenA, "{\"run_id\":\"run-a\"}");
            try {
                assertEquals(HttpResponseStatus.OK, resumeOwnRes.status());
                JsonNode resumed = MAPPER.readTree(resumeOwnRes.content().toString(CharsetUtil.UTF_8));
                assertEquals("a resumed", resumed.path("response").asText());
                assertEquals(1, openAiCalls.get());
            } finally {
                resumeOwnRes.release();
            }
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
            AuthVerifier verifier = new AuthVerifier(TEST_SECRET, validateUri, HttpClient.newHttpClient());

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
        AuthVerifier deadVerifier = new AuthVerifier(TEST_SECRET, deadUri, HttpClient.newHttpClient());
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

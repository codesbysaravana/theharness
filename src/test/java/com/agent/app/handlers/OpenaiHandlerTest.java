package com.agent.app.handlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.App;
import com.agent.app.router.DispatcherHandler;
import com.agent.app.router.Router;
import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.services.CannedModelProvider;
import com.agent.app.services.LLMService;
import com.agent.app.services.OpenAiModelProvider;
import com.agent.app.services.RunAdmission.CapacityException;
import com.agent.app.services.LLMService.RunResult;
import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.CharsetUtil;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OpenaiHandlerTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void chatReturnsRunIdAndResponse() throws Exception {
        LLMService service = new StubLLMService() {
            @Override
            public CompletableFuture<RunResult> startAsync(String runId, String prompt) {
                return CompletableFuture.completedFuture(new RunResult(runId, "echo:" + prompt));
            }
        };

        FullHttpResponse res = dispatch(service, HttpMethod.POST, "/chat", "{\"prompt\":\"hi\"}");
        try {
            assertEquals(HttpResponseStatus.OK, res.status());
            JsonNode json = mapper.readTree(res.content().toString(CharsetUtil.UTF_8));
            assertFalse(json.path("run_id").asText().isBlank());
            assertEquals("echo:hi", json.path("response").asText());
        } finally {
            res.release();
        }
    }

    @Test
    void chatErrorIncludesRunIdForResume() throws Exception {
        LLMService service = new StubLLMService() {
            @Override
            public CompletableFuture<RunResult> startAsync(String runId, String prompt) {
                return CompletableFuture.failedFuture(new RuntimeException("OpenAI timeout"));
            }
        };

        FullHttpResponse res = dispatch(service, HttpMethod.POST, "/chat", "{\"prompt\":\"hi\"}");
        try {
            assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, res.status());
            JsonNode json = mapper.readTree(res.content().toString(CharsetUtil.UTF_8));
            assertFalse(json.path("run_id").asText().isBlank());
            // The run id is what lets the caller resume, so it survives; an unexpected internal
            // failure does not get to put its own message in the answer.
            assertEquals("Internal server error", json.path("error").asText());
        } finally {
            res.release();
        }
    }

    @Test
    void resumeMissingRunIdReturnsBadRequest() throws Exception {
        FullHttpResponse res = dispatch(new StubLLMService(), HttpMethod.POST, "/resume", "{}");
        try {
            assertEquals(HttpResponseStatus.BAD_REQUEST, res.status());
            JsonNode json = mapper.readTree(res.content().toString(CharsetUtil.UTF_8));
            assertEquals("Missing 'run_id' field", json.path("error").asText());
        } finally {
            res.release();
        }
    }

    @Test
    void resumeInterruptedRunWithoutRetryReturnsConflict() throws Exception {
        LLMService service = new StubLLMService() {
            @Override
            public CompletableFuture<RunResult> resumeAsync(String runId, boolean retryRunning) {
                return CompletableFuture.failedFuture(new IllegalStateException("Interrupted while RUNNING"));
            }
        };

        FullHttpResponse res = dispatch(service, HttpMethod.POST, "/resume", "{\"run_id\":\"run-1\"}");
        try {
            assertEquals(HttpResponseStatus.CONFLICT, res.status());
            JsonNode json = mapper.readTree(res.content().toString(CharsetUtil.UTF_8));
            assertEquals("run-1", json.path("run_id").asText());
            assertEquals("Interrupted while RUNNING", json.path("error").asText());
        } finally {
            res.release();
        }
    }

    @Test
    void anAsyncResumeOfARunWithARunningToolIsRefusedByTheServiceRule() throws Exception {
        RunRecord interrupted = new RunRecord("run-x", "fix the build");
        interrupted.status = RunStatus.RUNNING;
        interrupted.currentToolCalls = new java.util.ArrayList<>(List.of(
                new com.agent.app.runs.RunRecord.ToolCall(
                        "call_1", "run_command", "{}", com.agent.app.runs.RunRecord.ToolCallStatus.RUNNING, null)));

        AtomicBoolean resumed = new AtomicBoolean(false);
        LLMService service = new StubLLMService() {
            @Override
            public CompletableFuture<RunRecord> getRunAsync(String runId, String userId) {
                return CompletableFuture.completedFuture(interrupted);
            }

            @Override
            public CompletableFuture<RunResult> resumeAsync(String runId, boolean retryRunning, String userId) {
                resumed.set(true);
                return CompletableFuture.completedFuture(new RunResult(runId, "should not happen"));
            }
        };

        Router router = new Router();
        OpenaiHandler handler = new OpenaiHandler(service);
        router.addRoute(HttpMethod.POST, "/resume", handler::resume);
        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router));
        channel.writeInbound(new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                HttpMethod.POST,
                "/resume",
                Unpooled.copiedBuffer("{\"run_id\":\"run-x\",\"async\":true}", CharsetUtil.UTF_8)
        ));

        FullHttpResponse res = null;
        for (int attempt = 0; attempt < 100 && res == null; attempt++) {
            channel.runPendingTasks();
            res = channel.readOutbound();
            if (res == null) {
                Thread.sleep(10);
            }
        }
        assertTrue(res != null, "the handler answered");
        try {
            assertEquals(HttpResponseStatus.CONFLICT, res.status());
            String error = mapper.readTree(res.content().toString(CharsetUtil.UTF_8)).path("error").asText();
            assertTrue(error.contains("retry_running=true"), error);
            assertTrue(error.contains("run_command"), error);
            assertFalse(resumed.get(), "a refused resume must not start a run");
        } finally {
            res.release();
        }
    }

    @Test
    void resumePassesRetryRunningFlagAndReturnsResult() throws Exception {
        AtomicReference<String> seenRunId = new AtomicReference<>();
        AtomicBoolean seenRetry = new AtomicBoolean(false);
        LLMService service = new StubLLMService() {
            @Override
            public CompletableFuture<RunResult> resumeAsync(String runId, boolean retryRunning) {
                seenRunId.set(runId);
                seenRetry.set(retryRunning);
                return CompletableFuture.completedFuture(new RunResult(runId, "resumed ok"));
            }
        };

        FullHttpResponse res = dispatch(
                service,
                HttpMethod.POST,
                "/resume",
                "{\"run_id\":\"run-9\",\"retry_running\":true}"
        );
        try {
            assertEquals(HttpResponseStatus.OK, res.status());
            assertEquals("run-9", seenRunId.get());
            assertTrue(seenRetry.get());
            JsonNode json = mapper.readTree(res.content().toString(CharsetUtil.UTF_8));
            assertEquals("run-9", json.path("run_id").asText());
            assertEquals("resumed ok", json.path("response").asText());
        } finally {
            res.release();
        }
    }

    @Test
    void listRunsReturnsRunSummariesWithStatusAndStep() throws Exception {
        RunRecord r1 = new RunRecord("run-1", "hi");
        r1.status = RunStatus.COMPLETED;
        r1.step = 2;
        r1.containerId = "cid-1";

        RunRecord r2 = new RunRecord("run-2", "fix tests");
        r2.status = RunStatus.RUNNING;
        r2.step = 1;

        LLMService service = new StubLLMService() {
            @Override
            public CompletableFuture<List<RunRecord>> listRunsAsync() {
                return CompletableFuture.completedFuture(List.of(r1, r2));
            }
        };

        FullHttpResponse res = dispatch(service, HttpMethod.GET, "/runs", "");
        try {
            assertEquals(HttpResponseStatus.OK, res.status());
            JsonNode runs = mapper.readTree(res.content().toString(CharsetUtil.UTF_8)).path("runs");
            assertEquals(2, runs.size());
            assertEquals("run-1", runs.get(0).path("run_id").asText());
            assertEquals("COMPLETED", runs.get(0).path("status").asText());
            assertEquals(2, runs.get(0).path("step").asInt());
            assertEquals("cid-1", runs.get(0).path("container_id").asText());
            assertEquals("run-2", runs.get(1).path("run_id").asText());
            assertEquals("RUNNING", runs.get(1).path("status").asText());
            assertEquals(1, runs.get(1).path("step").asInt());
        } finally {
            res.release();
        }
    }

    @Test
    void corsAnswersAPreflightOnlyForAConfiguredOrigin() throws Exception {
        Router router = new Router();
        OpenaiHandler handler = new OpenaiHandler(new StubLLMService() {
            @Override
            public CompletableFuture<List<RunRecord>> listRunsAsync() {
                return CompletableFuture.completedFuture(List.of());
            }
        });
        router.addRoute(HttpMethod.GET, "/runs", handler::listRuns);
        router.addRoute(HttpMethod.POST, "/chat", handler);

        EmbeddedChannel preflightChannel = new EmbeddedChannel(App.createCorsHandler(List.of("http://localhost:5173")), new DispatcherHandler(router));
        FullHttpRequest preflightReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.OPTIONS, "/chat");
        preflightReq.headers().set(HttpHeaderNames.ORIGIN, "http://localhost:5173");
        preflightReq.headers().set(HttpHeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "POST");
        preflightReq.headers().set(HttpHeaderNames.ACCESS_CONTROL_REQUEST_HEADERS, "content-type");
        preflightChannel.writeInbound(preflightReq);
        FullHttpResponse preflightRes = preflightChannel.readOutbound();
        try {
            assertEquals(HttpResponseStatus.OK, preflightRes.status());
            assertEquals("http://localhost:5173",
                    preflightRes.headers().get(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN));
            assertTrue(preflightRes.headers().get(HttpHeaderNames.ACCESS_CONTROL_ALLOW_METHODS).contains("POST"));
        } finally {
            preflightRes.release();
        }

        EmbeddedChannel getChannel = new EmbeddedChannel(App.createCorsHandler(List.of("http://localhost:5173")), new DispatcherHandler(router));
        FullHttpRequest getReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/runs");
        getReq.headers().set(HttpHeaderNames.ORIGIN, "http://localhost:5173");
        getChannel.writeInbound(getReq);
        getChannel.runPendingTasks();
        FullHttpResponse getRes = getChannel.readOutbound();
        try {
            assertEquals(HttpResponseStatus.OK, getRes.status());
            assertEquals("http://localhost:5173",
                    getRes.headers().get(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN));
        } finally {
            getRes.release();
        }
    }

    @Test
    void asyncChatReturnsAcceptedAndStreamsLiveSseUntilDone(@TempDir Path tempDir) throws Exception {
        FileRunStore store = new FileRunStore(tempDir);
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("ping", "Returns pong", null, args -> "pong"));

        CountDownLatch step1Entered = new CountDownLatch(1);
        CountDownLatch allowProceed = new CountDownLatch(1);

        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        LLMService service = new LLMService(registry, store, new CannedModelProvider(body -> {
                if (calls.incrementAndGet() == 1) {
                    step1Entered.countDown();
                    assertTrue(allowProceed.await(5, TimeUnit.SECONDS));
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "usage": { "input_tokens": 120, "output_tokens": 25 },
                              "output": [
                                { "type": "function_call", "call_id": "call_1", "name": "ping", "arguments": "{}" }
                              ]
                            }
                            """);
                }
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "usage": { "input_tokens": 150, "output_tokens": 30 },
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "ponged" } ] }
                          ]
                        }
                        """);
                }));

        Router router = new Router();
        OpenaiHandler handler = new OpenaiHandler(service);
        router.addRoute(HttpMethod.GET, "/runs/{id}/events", handler::streamRunEvents);
        router.addRoute(HttpMethod.POST, "/chat", handler);

        EmbeddedChannel chatChannel = new EmbeddedChannel(new DispatcherHandler(router));
        chatChannel.writeInbound(new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                HttpMethod.POST,
                "/chat",
                Unpooled.copiedBuffer("{\"prompt\":\"ping now\",\"async\":true}", CharsetUtil.UTF_8)
        ));
        chatChannel.runPendingTasks();
        FullHttpResponse accepted = chatChannel.readOutbound();
        String runId;
        try {
            assertEquals(HttpResponseStatus.ACCEPTED, accepted.status());
            JsonNode json = mapper.readTree(accepted.content().toString(CharsetUtil.UTF_8));
            runId = json.path("run_id").asText();
            assertEquals("IN_PROGRESS", json.path("status").asText());
        } finally {
            accepted.release();
        }

        assertTrue(step1Entered.await(5, TimeUnit.SECONDS));

        EmbeddedChannel sseChannel = new EmbeddedChannel(new DispatcherHandler(router));
        sseChannel.writeInbound(new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/runs/" + runId + "/events"));

        long headerDeadline = System.currentTimeMillis() + 5000;
        HttpResponse sseHeaders = null;
        while (sseHeaders == null && System.currentTimeMillis() < headerDeadline) {
            sseChannel.runPendingTasks();
            sseHeaders = sseChannel.readOutbound();
            if (sseHeaders == null) {
                Thread.sleep(10);
            }
        }
        assertTrue(sseHeaders != null);
        assertEquals(HttpResponseStatus.OK, sseHeaders.status());
        assertTrue(sseHeaders.headers().get(HttpHeaderNames.CONTENT_TYPE).startsWith("text/event-stream"));

        allowProceed.countDown();

        StringBuilder streamText = new StringBuilder();
        boolean sawLast = false;
        long streamDeadline = System.currentTimeMillis() + 5000;
        while (!sawLast && System.currentTimeMillis() < streamDeadline) {
            sseChannel.runPendingTasks();
            Object msg = sseChannel.readOutbound();
            if (msg == null) {
                Thread.sleep(10);
                continue;
            }
            if (msg instanceof HttpContent content) {
                streamText.append(content.content().toString(CharsetUtil.UTF_8));
                if (msg instanceof LastHttpContent) {
                    sawLast = true;
                }
                content.release();
            }
        }

        assertTrue(sawLast, "Expected SSE stream to end with LastHttpContent");
        String ssePayload = streamText.toString();
        assertTrue(ssePayload.contains("event: snapshot\n"));
        assertTrue(ssePayload.contains("event: update\n"));
        assertTrue(ssePayload.contains("event: done\n"));
        assertTrue(ssePayload.contains("\"final_response\":\"ponged\""));
        assertEquals(0, service.subscriberCount(runId));
    }

    @Test
    void streamsModelOutputAsDeltaEventsWhileTheModelCallIsStillRunning(@TempDir Path tempDir) throws Exception {
        FileRunStore store = new FileRunStore(tempDir);
        java.io.PipedOutputStream modelOut = new java.io.PipedOutputStream();
        java.io.PipedInputStream modelIn = new java.io.PipedInputStream(modelOut, 1 << 16);
        CountDownLatch streamOpened = new CountDownLatch(1);

        OpenAiModelProvider model = new OpenAiModelProvider(null, "test-key", "test-model", null, ms -> {}, () -> 0.5) {
            @Override
            protected java.net.http.HttpResponse<java.io.InputStream> sendStreamingRequest(java.net.http.HttpRequest request) {
                streamOpened.countDown();
                return new PipedStreamResponse(request, modelIn);
            }
        };
        LLMService service = new LLMService(new ToolRegistry(), store, model);
        service.enableModelStreaming(true);

        Router router = new Router();
        OpenaiHandler handler = new OpenaiHandler(service);
        router.addRoute(HttpMethod.GET, "/runs/{id}/events", handler::streamRunEvents);
        router.addRoute(HttpMethod.POST, "/chat", handler);

        EmbeddedChannel chatChannel = new EmbeddedChannel(new DispatcherHandler(router));
        chatChannel.writeInbound(new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.POST, "/chat",
                Unpooled.copiedBuffer("{\"prompt\":\"say hello\",\"async\":true}", CharsetUtil.UTF_8)
        ));
        chatChannel.runPendingTasks();
        FullHttpResponse accepted = chatChannel.readOutbound();
        String runId;
        try {
            runId = mapper.readTree(accepted.content().toString(CharsetUtil.UTF_8)).path("run_id").asText();
        } finally {
            accepted.release();
        }
        assertTrue(streamOpened.await(5, TimeUnit.SECONDS));

        EmbeddedChannel sseChannel = new EmbeddedChannel(new DispatcherHandler(router));
        sseChannel.writeInbound(new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/runs/" + runId + "/events"));

        StringBuilder text = new StringBuilder();
        boolean sawLast = false;
        long deadline = System.currentTimeMillis() + 8000;

        modelOut.write(("event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"Hel\"}\n\n")
                .getBytes(CharsetUtil.UTF_8));
        modelOut.flush();
        while (!text.toString().contains("\"text\":\"Hel\"") && System.currentTimeMillis() < deadline) {
            sseChannel.runPendingTasks();
            Object msg = sseChannel.readOutbound();
            if (msg == null) {
                Thread.sleep(10);
            } else if (msg instanceof HttpContent content) {
                text.append(content.content().toString(CharsetUtil.UTF_8));
                content.release();
            }
        }
        assertTrue(text.toString().contains("event: delta\n"), text.toString());
        assertTrue(text.toString().contains("{\"kind\":\"text\",\"text\":\"Hel\"}"), text.toString());
        assertFalse(text.toString().contains("event: done"), "the call is still running");

        modelOut.write(("event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"lo\"}\n\n"
                + "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"Hello\"}]}]}}\n\n")
                .getBytes(CharsetUtil.UTF_8));
        modelOut.close();
        while (!sawLast && System.currentTimeMillis() < deadline) {
            sseChannel.runPendingTasks();
            Object msg = sseChannel.readOutbound();
            if (msg == null) {
                Thread.sleep(10);
            } else if (msg instanceof HttpContent content) {
                text.append(content.content().toString(CharsetUtil.UTF_8));
                sawLast = msg instanceof LastHttpContent;
                content.release();
            }
        }
        assertTrue(sawLast, "the stream ends when the run is done");
        assertTrue(text.toString().contains("{\"kind\":\"text\",\"text\":\"lo\"}"), text.toString());
        assertTrue(text.toString().contains("event: done\n"));
        assertTrue(text.toString().contains("\"final_response\":\"Hello\""), text.toString());
        assertEquals(0, service.subscriberCount(runId));
    }

    private static final class PipedStreamResponse implements java.net.http.HttpResponse<java.io.InputStream> {
        private final java.net.http.HttpRequest request;
        private final java.io.InputStream body;

        PipedStreamResponse(java.net.http.HttpRequest request, java.io.InputStream body) {
            this.request = request;
            this.body = body;
        }

        @Override public int statusCode() { return 200; }
        @Override public java.net.http.HttpRequest request() { return request; }
        @Override public java.util.Optional<java.net.http.HttpResponse<java.io.InputStream>> previousResponse() { return java.util.Optional.empty(); }
        @Override public java.net.http.HttpHeaders headers() { return java.net.http.HttpHeaders.of(java.util.Map.of(), (k, v) -> true); }
        @Override public java.io.InputStream body() { return body; }
        @Override public java.util.Optional<javax.net.ssl.SSLSession> sslSession() { return java.util.Optional.empty(); }
        @Override public java.net.URI uri() { return request.uri(); }
        @Override public java.net.http.HttpClient.Version version() { return java.net.http.HttpClient.Version.HTTP_1_1; }
    }

    @Test
    void chatAndAsyncResumeReturnTooManyRequestsWithRetryAfterWhenFull() throws Exception {
        LLMService service = new StubLLMService() {
            @Override
            public CompletableFuture<RunResult> startAsync(String runId, String prompt, String userId) {
                return CompletableFuture.failedFuture(
                        new CapacityException(7, "Too many concurrent runs in progress; retry shortly")
                );
            }

            @Override
            public CompletableFuture<RunRecord> getRunAsync(String runId, String userId) {
                RunRecord record = new RunRecord(runId, "hi");
                record.status = RunStatus.FAILED;
                return CompletableFuture.completedFuture(record);
            }

            @Override
            public CompletableFuture<RunResult> resumeAsync(String runId, boolean retryRunning, String userId) {
                return CompletableFuture.failedFuture(
                        new CapacityException(7, "Too many concurrent runs in progress; retry shortly")
                );
            }
        };

        for (String payload : List.of("{\"prompt\":\"hi\"}", "{\"prompt\":\"hi\",\"async\":true}")) {
            FullHttpResponse res = dispatch(service, HttpMethod.POST, "/chat", payload);
            try {
                assertEquals(HttpResponseStatus.TOO_MANY_REQUESTS, res.status());
                assertEquals("7", res.headers().get(HttpHeaderNames.RETRY_AFTER));
                JsonNode json = mapper.readTree(res.content().toString(CharsetUtil.UTF_8));
                assertEquals("Too many concurrent runs in progress; retry shortly", json.path("error").asText());
            } finally {
                res.release();
            }
        }

        FullHttpResponse resumeRes = dispatch(service, HttpMethod.POST, "/resume",
                "{\"run_id\":\"run-1\",\"async\":true}");
        try {
            assertEquals(HttpResponseStatus.TOO_MANY_REQUESTS, resumeRes.status());
            assertEquals("7", resumeRes.headers().get(HttpHeaderNames.RETRY_AFTER));
        } finally {
            resumeRes.release();
        }
    }

    @Test
    void chatAcceptsOptionalRunIdAndRejectsDuplicatesOrInvalidIds() throws Exception {
        LLMService service = new StubLLMService() {
            @Override
            public boolean runExists(String runId) {
                return "existing-run".equals(runId);
            }

            @Override
            public CompletableFuture<RunResult> startAsync(String runId, String prompt) {
                return CompletableFuture.completedFuture(new RunResult(runId, "ok:" + runId));
            }
        };

        FullHttpResponse ok = dispatch(service, HttpMethod.POST, "/chat",
                "{\"run_id\":\"demo-repo-1\",\"prompt\":\"fix test\"}");
        try {
            assertEquals(HttpResponseStatus.OK, ok.status());
            JsonNode json = mapper.readTree(ok.content().toString(CharsetUtil.UTF_8));
            assertEquals("demo-repo-1", json.path("run_id").asText());
            assertEquals("ok:demo-repo-1", json.path("response").asText());
        } finally {
            ok.release();
        }

        FullHttpResponse duplicate = dispatch(service, HttpMethod.POST, "/chat",
                "{\"run_id\":\"existing-run\",\"prompt\":\"fix test\"}");
        try {
            assertEquals(HttpResponseStatus.CONFLICT, duplicate.status());
        } finally {
            duplicate.release();
        }

        FullHttpResponse invalid = dispatch(service, HttpMethod.POST, "/chat",
                "{\"run_id\":\"../escape\",\"prompt\":\"fix test\"}");
        try {
            assertEquals(HttpResponseStatus.BAD_REQUEST, invalid.status());
        } finally {
            invalid.release();
        }
    }

    @Test
    void listRunsParsesLimitAndCancelRouteCancelsOwnedRun() throws Exception {
        LLMService service = new StubLLMService() {
            @Override
            public CompletableFuture<List<RunRecord>> listRunsAsync(String userId, Integer limit) {
                assertEquals(2, limit);
                return CompletableFuture.completedFuture(
                        List.of(new RunRecord("r1", "one"), new RunRecord("r2", "two"))
                );
            }

            @Override
            public CompletableFuture<RunRecord> cancelRunAsync(String runId, String userId) {
                if ("missing".equals(runId)) {
                    return CompletableFuture.failedFuture(new java.util.NoSuchElementException("Run not found: " + runId));
                }
                RunRecord rec = new RunRecord(runId, "cancel me");
                rec.status = RunStatus.CANCELLED;
                rec.error = "Run cancelled by user";
                return CompletableFuture.completedFuture(rec);
            }
        };

        FullHttpResponse limited = dispatch(service, HttpMethod.GET, "/runs?limit=2", "");
        try {
            assertEquals(HttpResponseStatus.OK, limited.status());
            JsonNode json = mapper.readTree(limited.content().toString(CharsetUtil.UTF_8));
            assertEquals(2, json.path("runs").size());
        } finally {
            limited.release();
        }

        FullHttpResponse badLimit = dispatch(service, HttpMethod.GET, "/runs?limit=0", "");
        try {
            assertEquals(HttpResponseStatus.BAD_REQUEST, badLimit.status());
        } finally {
            badLimit.release();
        }

        FullHttpResponse cancelled = dispatch(service, HttpMethod.POST, "/runs/run-9/cancel", "");
        try {
            assertEquals(HttpResponseStatus.OK, cancelled.status());
            JsonNode json = mapper.readTree(cancelled.content().toString(CharsetUtil.UTF_8));
            assertEquals("CANCELLED", json.path("status").asText());
        } finally {
            cancelled.release();
        }

        FullHttpResponse missing = dispatch(service, HttpMethod.POST, "/runs/missing/cancel", "");
        try {
            assertEquals(HttpResponseStatus.NOT_FOUND, missing.status());
        } finally {
            missing.release();
        }
    }

    @Test
    void runDetailExposesStartupAndTheFirstCallTimings() throws Exception {
        RunRecord record = new RunRecord("run-timed", "timed");
        record.status = RunStatus.COMPLETED;
        record.admittedAt = 1_000L;
        record.firstModelCallAt = 1_120L;
        record.firstToolCallAt = 1_400L;
        record.sandboxReadyAt = 1_950L;
        record.endedAt = 4_000L;

        LLMService service = new StubLLMService() {
            @Override
            public CompletableFuture<RunRecord> getRunAsync(String runId, String userId) {
                return CompletableFuture.completedFuture(record);
            }
        };

        FullHttpResponse res = dispatch(service, HttpMethod.GET, "/runs/run-timed", "");
        try {
            assertEquals(HttpResponseStatus.OK, res.status());
            JsonNode json = mapper.readTree(res.content().toString(CharsetUtil.UTF_8));
            assertEquals(1_000L, json.path("admitted_at").asLong());
            assertEquals(1_950L, json.path("sandbox_ready_at").asLong());
            assertEquals(950L, json.path("startup_ms").asLong());
            assertEquals(120L, json.path("time_to_first_model_call_ms").asLong());
            assertEquals(400L, json.path("time_to_first_tool_call_ms").asLong());
            assertEquals(3_000L, json.path("total_ms").asLong());
        } finally {
            res.release();
        }
    }

    @Test
    void runDetailOmitsStartupWhenNoSandboxWasEverMade() throws Exception {
        RunRecord record = new RunRecord("run-plain", "no tools");
        record.status = RunStatus.COMPLETED;
        record.admittedAt = 2_000L;
        record.firstModelCallAt = 2_030L;
        record.endedAt = 2_500L;

        LLMService service = new StubLLMService() {
            @Override
            public CompletableFuture<RunRecord> getRunAsync(String runId, String userId) {
                return CompletableFuture.completedFuture(record);
            }
        };

        FullHttpResponse res = dispatch(service, HttpMethod.GET, "/runs/run-plain", "");
        try {
            assertEquals(HttpResponseStatus.OK, res.status());
            JsonNode json = mapper.readTree(res.content().toString(CharsetUtil.UTF_8));
            assertFalse(json.has("startup_ms"), "no container means no startup figure");
            assertFalse(json.has("sandbox_ready_at"));
            assertEquals(500L, json.path("total_ms").asLong());
        } finally {
            res.release();
        }
    }

    @Test
    void aBodyThatCouldNotBeBuiltAnswers500NotA200() throws Exception {
        ObjectMapper failing = new ObjectMapper() {
            @Override
            public String writeValueAsString(Object value) throws com.fasterxml.jackson.core.JsonProcessingException {
                throw new com.fasterxml.jackson.core.JsonProcessingException("boom") {};
            }
        };

        Router router = new Router();
        OpenaiHandler handler = new OpenaiHandler(new StubLLMService(), failing);
        router.addRoute(HttpMethod.GET, "/runs", handler::listRuns);

        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router));
        channel.writeInbound(new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                HttpMethod.GET,
                "/runs",
                Unpooled.copiedBuffer("", CharsetUtil.UTF_8)
        ));

        FullHttpResponse res = null;
        for (int attempt = 0; attempt < 100 && res == null; attempt++) {
            channel.runPendingTasks();
            res = channel.readOutbound();
            if (res == null) {
                Thread.sleep(10);
            }
        }
        assertTrue(res != null, "the handler answered with something");
        try {
            assertEquals(500, res.status().code(), "a body that could not be built is a server error, not a 200");
        } finally {
            res.release();
        }
    }

    @Test
    void aStreamWritesTheResponseHeadBeforeAnyFrame() throws Exception {
        com.agent.app.runs.RunRecord record = new com.agent.app.runs.RunRecord("run-head", "prompt");
        LLMService service = new LLMService(new ToolRegistry(), new com.agent.app.runs.RunStore() {
            @Override
            public void save(com.agent.app.runs.RunRecord toSave) {}

            @Override
            public java.util.Optional<com.agent.app.runs.RunRecord> load(String runId) {
                return java.util.Optional.of(record);
            }
        }, new CannedModelProvider(body -> {
            throw new IllegalStateException("no model call expected");
        })) {
            @Override
            public AutoCloseable subscribeRun(String runId, java.util.function.Consumer<com.agent.app.runs.RunRecord> listener) {
                // The update lands the moment the stream subscribes, which is before the head is out.
                listener.accept(record);
                return () -> {};
            }
        };

        Router router = new Router();
        OpenaiHandler handler = new OpenaiHandler(service);
        router.addRoute(HttpMethod.GET, "/runs/{id}/events", handler::streamRunEvents);
        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router));
        channel.writeInbound(new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                HttpMethod.GET,
                "/runs/run-head/events",
                Unpooled.copiedBuffer("", CharsetUtil.UTF_8)
        ));
        Object first = null;
        for (int attempt = 0; attempt < 100 && first == null; attempt++) {
            channel.runPendingTasks();
            first = channel.readOutbound();
            if (first == null) {
                Thread.sleep(10);
            }
        }
        assertTrue(first instanceof io.netty.handler.codec.http.HttpResponse,
                "the response head must go out before any event frame, got " + first);
        assertEquals(200, ((io.netty.handler.codec.http.HttpResponse) first).status().code());
    }

    @Test
    void aStreamEndsInsteadOfSendingAFrameWithANullRun() throws Exception {
        com.agent.app.runs.RunRecord record = new com.agent.app.runs.RunRecord("run-null", "prompt");
        LLMService service = new LLMService(new ToolRegistry(), new com.agent.app.runs.RunStore() {
            @Override
            public void save(com.agent.app.runs.RunRecord toSave) {}

            @Override
            public java.util.Optional<com.agent.app.runs.RunRecord> load(String runId) {
                return java.util.Optional.of(record);
            }
        }, new CannedModelProvider(body -> {
            throw new IllegalStateException("no model call expected");
        })) {
            @Override
            public AutoCloseable subscribeRun(String runId, java.util.function.Consumer<com.agent.app.runs.RunRecord> listener) {
                listener.accept(record);
                return () -> {};
            }
        };

        ObjectMapper failing = new ObjectMapper() {
            @Override
            public String writeValueAsString(Object value) throws com.fasterxml.jackson.core.JsonProcessingException {
                throw new com.fasterxml.jackson.core.JsonProcessingException("boom") {};
            }
        };

        Router router = new Router();
        OpenaiHandler handler = new OpenaiHandler(service, failing);
        router.addRoute(HttpMethod.GET, "/runs/{id}/events", handler::streamRunEvents);
        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router));
        channel.writeInbound(new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                HttpMethod.GET,
                "/runs/run-null/events",
                Unpooled.copiedBuffer("", CharsetUtil.UTF_8)
        ));

        boolean nullFrame = false;
        for (int attempt = 0; attempt < 100; attempt++) {
            channel.runPendingTasks();
            Object out = channel.readOutbound();
            if (out == null) {
                if (!channel.isOpen()) {
                    break;
                }
                Thread.sleep(10);
                continue;
            }
            if (out instanceof io.netty.handler.codec.http.HttpContent content) {
                String frame = content.content().toString(CharsetUtil.UTF_8);
                if (frame.contains("data: null")) {
                    nullFrame = true;
                }
            }
            io.netty.util.ReferenceCountUtil.release(out);
        }
        assertFalse(nullFrame, "a run that cannot be serialized must not go out as a null frame");
        assertFalse(channel.isOpen(), "the stream ends when its run cannot be written");
    }

    @Test
    void streamRunEventsReplaysAfterLastEventIdDedupesAndOmitsIdOnDelta() throws Exception {
        com.agent.app.runs.RunEventBus bus = new com.agent.app.runs.RunEventBus();
        com.agent.app.runs.RunRecord record = new com.agent.app.runs.RunRecord("run-replay", "prompt");
        record.status = com.agent.app.runs.RunStatus.RUNNING;
        record.step = 1;
        var ev1 = new com.agent.app.runs.RunRecord.TraceEvent(
                100L, "ev-step-1", "step", 0, "step 1", null, null, null, null, null, null, null, null);
        var ev2 = new com.agent.app.runs.RunRecord.TraceEvent(
                200L, "ev-tool-1", "tool", 2, "run_command", "{}", null, 5L, null, null, null,
                com.agent.app.runs.RunRecord.ToolCallStatus.COMPLETED, null);
        var ev3 = new com.agent.app.runs.RunRecord.TraceEvent(
                300L, "ev-step-2", "step", 0, "step 2", null, null, null, null, null, null, null, null);
        record.events = new java.util.ArrayList<>(java.util.List.of(ev1, ev2));

        com.agent.app.runs.RunStore store = new com.agent.app.runs.RunStore() {
            @Override
            public void save(com.agent.app.runs.RunRecord toSave) {}

            @Override
            public java.util.Optional<com.agent.app.runs.RunRecord> load(String runId) {
                return java.util.Optional.of(record);
            }
        };

        LLMService service = new LLMService(
                new ToolRegistry(),
                store,
                bus,
                new com.agent.app.workspace.WorkspaceManager(),
                new com.agent.app.tools.SandboxExecutor() {
                    @Override public ExecutionResult execute(Request request) { return new ExecutionResult(0, "", false); }
                    @Override public void release(String runId) {}
                    @Override public int sweepOrphans(java.util.Set<String> liveRunIds) { return 0; }
                },
                new com.agent.app.conversations.FileConversationStore(java.nio.file.Path.of("target/test-conv-replay")),
                new CannedModelProvider(body -> {
                    throw new IllegalStateException("no model call expected");
                })
        ) {
            @Override
            public java.util.concurrent.CompletableFuture<com.agent.app.runs.RunStore.ReplaySlice> getRunReplayAsync(
                    String runId, Long afterCursor, String userId) {
                // Simulate a stale update (cursor=2) arriving before head completes, then send replay(cursor=2)
                bus.publishEvent(2L, record, ev2);
                return super.getRunReplayAsync(runId, afterCursor, userId);
            }
        };

        Router router = new Router();
        OpenaiHandler handler = new OpenaiHandler(service);
        router.addRoute(HttpMethod.GET, "/runs/{id}/events", handler::streamRunEvents);
        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router));
        DefaultFullHttpRequest req = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                HttpMethod.GET,
                "/runs/run-replay/events",
                Unpooled.copiedBuffer("", CharsetUtil.UTF_8)
        );
        req.headers().set("Last-Event-ID", "1");
        channel.writeInbound(req);

        StringBuilder frames = new StringBuilder();
        for (int attempt = 0; attempt < 100; attempt++) {
            channel.runPendingTasks();
            Object out = channel.readOutbound();
            if (out == null) {
                if (frames.toString().contains("event: replay")) {
                    break;
                }
                Thread.sleep(10);
                continue;
            }
            if (out instanceof io.netty.handler.codec.http.HttpContent content) {
                frames.append(content.content().toString(CharsetUtil.UTF_8));
            }
            io.netty.util.ReferenceCountUtil.release(out);
        }
        String initial = frames.toString();
        assertTrue(initial.contains("id: 2\nevent: replay\n"), "expected id: 2 and replay event, got:\n" + initial);
        assertFalse(initial.contains("ev-step-1"), "ev-step-1 (cursor 1) must not be replayed");
        assertTrue(initial.contains("ev-tool-1"), "ev-tool-1 (cursor 2) must be replayed");
        // Duplicate buffered cursor=2 must be skipped
        assertEquals(initial.indexOf("ev-tool-1"), initial.lastIndexOf("ev-tool-1"));

        // Stream delta (no id:) then live event (cursor=3) then terminal state (cursor=4)
        bus.publishDelta("run-replay", "text", "hel");
        bus.publishEvent(3L, record, ev3);
        record.status = com.agent.app.runs.RunStatus.COMPLETED;
        bus.publishState(4L, record);

        StringBuilder live = new StringBuilder();
        for (int attempt = 0; attempt < 100; attempt++) {
            channel.runPendingTasks();
            Object out = channel.readOutbound();
            if (out == null) {
                if (!channel.isOpen() || live.toString().contains("event: done")) {
                    break;
                }
                Thread.sleep(10);
                continue;
            }
            if (out instanceof io.netty.handler.codec.http.HttpContent content) {
                live.append(content.content().toString(CharsetUtil.UTF_8));
            }
            io.netty.util.ReferenceCountUtil.release(out);
        }
        String tail = live.toString();
        assertTrue(tail.contains("event: delta\ndata:"), "delta frame missing");
        assertFalse(tail.contains("id: \nevent: delta"), "delta must not emit id");
        assertTrue(tail.contains("id: 3\nevent: update\n"), "live event must carry cursor 3, got:\n" + tail);
        assertTrue(tail.contains("ev-step-2"), tail);
        assertTrue(tail.contains("id: 4\nevent: done\n"), "terminal frame must carry cursor 4, got:\n" + tail);
    }

    @Test
    void streamRunEventsRejectsInvalidCursor() {
        StubLLMService service = new StubLLMService();
        Router router = new Router();
        OpenaiHandler handler = new OpenaiHandler(service);
        router.addRoute(HttpMethod.GET, "/runs/{id}/events", handler::streamRunEvents);

        EmbeddedChannel ch1 = new EmbeddedChannel(new DispatcherHandler(router));
        ch1.writeInbound(new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/runs/r1/events?afterSeq=-5",
                Unpooled.copiedBuffer("", CharsetUtil.UTF_8)));
        ch1.runPendingTasks();
        FullHttpResponse r1 = ch1.readOutbound();
        assertEquals(HttpResponseStatus.BAD_REQUEST, r1.status());

        EmbeddedChannel ch2 = new EmbeddedChannel(new DispatcherHandler(router));
        DefaultFullHttpRequest badHeader = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/runs/r1/events",
                Unpooled.copiedBuffer("", CharsetUtil.UTF_8));
        badHeader.headers().set("Last-Event-ID", "not-a-num");
        ch2.writeInbound(badHeader);
        ch2.runPendingTasks();
        FullHttpResponse r2 = ch2.readOutbound();
        assertEquals(HttpResponseStatus.BAD_REQUEST, r2.status());
    }

    private FullHttpResponse dispatch(LLMService service, HttpMethod method, String path, String body) {
        Router router = new Router();
        OpenaiHandler handler = new OpenaiHandler(service);
        router.addRoute(HttpMethod.GET, "/runs", handler::listRuns);
        router.addRoute(HttpMethod.GET, "/runs/{id}", handler::getRun);
        router.addRoute(HttpMethod.POST, "/runs/{id}/cancel", handler::cancelRun);
        router.addRoute(HttpMethod.POST, "/chat", handler);
        router.addRoute(HttpMethod.POST, "/resume", handler::resume);

        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router));
        FullHttpRequest req = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                method,
                path,
                Unpooled.copiedBuffer(body, CharsetUtil.UTF_8)
        );
        channel.writeInbound(req);
        channel.runPendingTasks();
        return channel.readOutbound();
    }

    private static class StubLLMService extends LLMService {
        StubLLMService() {
            super(new ToolRegistry(), new com.agent.app.runs.RunStore() {
                @Override
                public void save(com.agent.app.runs.RunRecord record) {}

                @Override
                public java.util.Optional<com.agent.app.runs.RunRecord> load(String runId) {
                    return java.util.Optional.empty();
                }
            }, new CannedModelProvider(body -> {
                throw new IllegalStateException("no model call expected");
            }));
        }
    }
}

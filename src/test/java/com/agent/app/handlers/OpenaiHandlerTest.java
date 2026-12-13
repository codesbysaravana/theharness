package com.agent.app.handlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.App;
import com.agent.app.router.DispatcherHandler;
import com.agent.app.router.Router;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.services.LLMService;
import com.agent.app.services.LLMService.RunResult;
import com.agent.app.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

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
            assertEquals("OpenAI timeout", json.path("error").asText());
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
    void corsAllowsPreflightAndBrowserRequests() throws Exception {
        Router router = new Router();
        OpenaiHandler handler = new OpenaiHandler(new StubLLMService() {
            @Override
            public CompletableFuture<List<RunRecord>> listRunsAsync() {
                return CompletableFuture.completedFuture(List.of());
            }
        });
        router.addRoute(HttpMethod.GET, "/runs", handler::listRuns);
        router.addRoute(HttpMethod.POST, "/chat", handler);

        EmbeddedChannel preflightChannel = new EmbeddedChannel(App.createCorsHandler(), new DispatcherHandler(router));
        FullHttpRequest preflightReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.OPTIONS, "/chat");
        preflightReq.headers().set(HttpHeaderNames.ORIGIN, "http://localhost:5173");
        preflightReq.headers().set(HttpHeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "POST");
        preflightReq.headers().set(HttpHeaderNames.ACCESS_CONTROL_REQUEST_HEADERS, "content-type");
        preflightChannel.writeInbound(preflightReq);
        FullHttpResponse preflightRes = preflightChannel.readOutbound();
        try {
            assertEquals(HttpResponseStatus.OK, preflightRes.status());
            assertEquals("*", preflightRes.headers().get(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN));
            assertTrue(preflightRes.headers().get(HttpHeaderNames.ACCESS_CONTROL_ALLOW_METHODS).contains("POST"));
        } finally {
            preflightRes.release();
        }

        EmbeddedChannel getChannel = new EmbeddedChannel(App.createCorsHandler(), new DispatcherHandler(router));
        FullHttpRequest getReq = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/runs");
        getReq.headers().set(HttpHeaderNames.ORIGIN, "http://localhost:5173");
        getChannel.writeInbound(getReq);
        getChannel.runPendingTasks();
        FullHttpResponse getRes = getChannel.readOutbound();
        try {
            assertEquals(HttpResponseStatus.OK, getRes.status());
            assertEquals("*", getRes.headers().get(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN));
        } finally {
            getRes.release();
        }
    }

    private FullHttpResponse dispatch(LLMService service, HttpMethod method, String path, String body) {
        Router router = new Router();
        OpenaiHandler handler = new OpenaiHandler(service);
        router.addRoute(HttpMethod.GET, "/runs", handler::listRuns);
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
            super(null, "test-key", new ToolRegistry(), new com.agent.app.runs.RunStore() {
                @Override
                public void save(com.agent.app.runs.RunRecord record) {}

                @Override
                public java.util.Optional<com.agent.app.runs.RunRecord> load(String runId) {
                    return java.util.Optional.empty();
                }
            });
        }
    }
}

package com.agent.app.handlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.auth.AuthFilter;
import com.agent.app.auth.AuthVerifier.AuthPrincipal;
import com.agent.app.conversations.InMemoryConversationStore;
import com.agent.app.router.DispatcherHandler;
import com.agent.app.router.Router;
import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.services.CannedModelProvider;
import com.agent.app.services.LLMService;
import com.agent.app.tools.SandboxExecutor;
import com.agent.app.tools.ToolRegistry;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the page reads back: the exception on the run, and the errors view listing only the caller's
 * own failures.
 */
class RunFailureViewTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static SandboxExecutor noSandbox() {
        return new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                return new ExecutionResult(0, "", false);
            }

            @Override
            public void release(String runId) {}

            @Override
            public int sweepOrphans(java.util.Set<String> liveRunIds) {
                return 0;
            }
        };
    }

    @Test
    void theRunDetailCarriesTheStackTraceForItsOwner(@TempDir Path tempDir) throws Exception {
        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        LLMService service = new LLMService(new ToolRegistry(), store, new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")), noSandbox(),
                new CannedModelProvider(body -> {
                    throw new IllegalStateException("the sandbox command died");
                }));
        try {
            service.start("run-detail", "go", "user-a");
        } catch (RuntimeException expected) {
            // the run failed; the record is what this test is about
        }

        FullHttpResponse response = get(service, "user-a", "/runs/run-detail");

        assertEquals(HttpResponseStatus.OK, response.status());
        JsonNode body = mapper.readTree(response.content().toString(CharsetUtil.UTF_8));
        JsonNode failure = body.path("failure");
        assertFalse(failure.isMissingNode(), "the detail must carry the failure: " + body);
        assertEquals("java.lang.IllegalStateException", failure.path("exception").asText());
        assertEquals("the sandbox command died", failure.path("message").asText());
        assertEquals("internal", failure.path("kind").asText());
        assertTrue(failure.path("stack_trace").asText().contains("RunFailureViewTest"),
                "the frames come back, with the class and the line");
        response.release();
    }

    @Test
    void theErrorsViewListsOnlyTheCallersFailures(@TempDir Path tempDir) throws Exception {
        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        store.save(failed("run-mine", "user-a", "java.lang.IllegalStateException", "mine"));
        store.save(failed("run-theirs", "user-b", "java.lang.RuntimeException", "theirs"));
        RunRecord done = new RunRecord("run-fine", "ok");
        done.userId = "user-a";
        done.status = RunStatus.COMPLETED;
        store.save(done);
        LLMService service = new LLMService(new ToolRegistry(), store, new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")), noSandbox(),
                new CannedModelProvider(body -> {
                    throw new IllegalStateException("no model call expected");
                }));

        FullHttpResponse response = get(service, "user-a", "/errors");

        assertEquals(HttpResponseStatus.OK, response.status());
        JsonNode body = mapper.readTree(response.content().toString(CharsetUtil.UTF_8));
        JsonNode errors = body.path("errors");
        assertEquals(1, errors.size(), body.toString());
        assertEquals("run-mine", errors.get(0).path("run_id").asText());
        assertEquals("java.lang.IllegalStateException", errors.get(0).path("failure").path("exception").asText());
        response.release();
    }

    @Test
    void anUnreadableRunIsNotAnotherUsersToRead(@TempDir Path tempDir) throws Exception {
        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        store.save(failed("run-theirs", "user-b", "java.lang.RuntimeException", "theirs"));
        LLMService service = new LLMService(new ToolRegistry(), store, new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")), noSandbox(),
                new CannedModelProvider(body -> {
                    throw new IllegalStateException("no model call expected");
                }));

        FullHttpResponse response = get(service, "user-a", "/runs/run-theirs");

        assertTrue(response.status() == HttpResponseStatus.NOT_FOUND
                        || response.status() == HttpResponseStatus.FORBIDDEN,
                "another user's run and its stack trace stay out of reach: " + response.status());
        response.release();
    }

    @Test
    void theSummaryOfAFailureIsOnTheListToo(@TempDir Path tempDir) throws Exception {
        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        RunRecord record = failed("run-list", "user-a", "java.lang.IllegalStateException", "listed");
        store.save(record);

        JsonNode listRow = RunView.list(List.of(record)).path("runs").get(0);

        assertEquals("FAILED", listRow.path("status").asText());
        assertEquals("listed", listRow.path("error").asText(),
                "the list keeps the sentence; the trace and the frames belong on the detail");
    }

    private static RunRecord failed(String runId, String userId, String exception, String message) {
        RunRecord record = new RunRecord(runId, "a prompt");
        record.userId = userId;
        record.status = RunStatus.FAILED;
        record.error = message;
        record.failure = new RunRecord.Failure(1_700_000_000_000L, "internal", exception, message,
                exception + ": " + message + "\n\tat com.agent.app.RunFailureViewTest.failed(RunFailureViewTest.java:1)",
                1);
        record.endedAt = 1_700_000_000_500L;
        return record;
    }

    private FullHttpResponse get(LLMService service, String userId, String path) {
        OpenaiHandler handler = new OpenaiHandler(service);
        Router router = new Router();
        router.addRoute(HttpMethod.GET, "/runs/{id}", handler::getRun);
        router.addRoute(HttpMethod.GET, "/errors", handler::listFailures);
        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router));
        channel.attr(AuthFilter.PRINCIPAL_ATTR).set(new AuthPrincipal(userId, "sid", "someone@example.com"));
        channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, path));
        // The handler answers from a virtual thread, so the write lands as a task on this channel's
        // executor rather than inside writeInbound: pump until it has.
        FullHttpResponse response = null;
        for (int i = 0; i < 500 && response == null; i++) {
            channel.runPendingTasks();
            response = channel.readOutbound();
            if (response == null) {
                try {
                    Thread.sleep(10L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        assertNotNull(response, "the handler answered");
        return response;
    }
}

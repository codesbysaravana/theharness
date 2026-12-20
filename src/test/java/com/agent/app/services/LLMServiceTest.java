package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.conversations.InMemoryConversationStore;
import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunRecord.ToolCallStatus;
import com.agent.app.runs.RunStatus;
import com.agent.app.runs.RunStore;
import com.agent.app.services.RunAdmission.CapacityException;
import com.agent.app.services.LLMService.RunResult;
import com.agent.app.tools.DockerCommandTool;
import com.agent.app.tools.SandboxExecutor;
import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LLMServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void releasesSandboxExecutorWhenTheRunCompletes(@TempDir Path tempDir) throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool(
                "shell",
                "Pretends to run a sandbox command.",
                null,
                (ctx, args) -> "exit_code: 0"
        ));

        List<String> releasedRuns = new ArrayList<>();
        SandboxExecutor fakeExecutor = new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                return new ExecutionResult(0, "", false);
            }

            @Override
            public void release(String runId) {
                releasedRuns.add(runId);
            }

            @Override
            public int sweepOrphans(java.util.Set<String> liveRunIds) {
                return 0;
            }
        };

        List<ObjectNode> requests = new ArrayList<>();
        LLMService service = new LLMService(registry, new FileRunStore(tempDir.resolve("runs")), new RunEventBus(), workspaces, fakeExecutor, new CannedModelProvider(body -> {
                requests.add(body);
                if (requests.size() == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "output": [
                                {
                                  "type": "function_call",
                                  "call_id": "call_1",
                                  "name": "shell",
                                  "arguments": "{\\"command\\":\\"ls\\"}"
                                }
                              ]
                            }
                            """);
                }
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            {
                              "type": "message",
                              "content": [
                                { "type": "output_text", "text": "done" }
                              ]
                            }
                          ]
                        }
                        """);
                }));

        RunResult result = service.start("run-1", "list the workspace");

        assertEquals("done", result.response());
        assertEquals(List.of("run-1"), releasedRuns, "executor must be released once the run completes");
    }

    @Test
    void generateAsyncRunsOnVirtualThread() {
        AtomicBoolean ranOnVirtualThread = new AtomicBoolean(false);
        LLMService service = new LLMService(new CannedModelProvider(body -> {
            throw new IllegalStateException("this test overrides generate(), so no model call happens");
        })) {
            @Override
            public String generate(String prompt) {
                ranOnVirtualThread.set(Thread.currentThread().isVirtual());
                return "echo:" + prompt;
            }
        };

        String result = service.generateAsync("hello").join();

        assertTrue(ranOnVirtualThread.get());
        assertEquals("echo:hello", result);
    }

    @Test
    void generateAsyncWrapsFailuresInCompletionException() {
        LLMService service = new LLMService(new CannedModelProvider(body -> {
            throw new IllegalStateException("this test overrides generate(), so no model call happens");
        })) {
            @Override
            public String generate(String prompt) {
                throw new IllegalArgumentException("bad prompt");
            }
        };

        CompletionException ex = assertThrows(
                CompletionException.class,
                () -> service.generateAsync("").join()
        );
        assertTrue(ex.getCause() instanceof IllegalArgumentException);
    }

    @Test
    void generateExecutesToolCallsAndReturnsFinalText() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool(
                "add",
                "Adds two numbers",
                null,
                args -> String.valueOf(args.path("a").asInt() + args.path("b").asInt())
        ));

        List<ObjectNode> capturedRequests = new ArrayList<>();
        LLMService service = new LLMService(registry, new CannedModelProvider(body -> {
                capturedRequests.add(body);
                if (capturedRequests.size() == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "output": [
                                {
                                  "type": "function_call",
                                  "call_id": "call_1",
                                  "name": "add",
                                  "arguments": "{\\"a\\":2,\\"b\\":3}"
                                }
                              ]
                            }
                            """);
                }
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            {
                              "type": "message",
                              "content": [
                                { "type": "output_text", "text": "The sum is 5" }
                              ]
                            }
                          ]
                        }
                        """);
                }));

        String reply = service.generate("What is 2 + 3?");

        assertEquals("The sum is 5", reply);
        assertEquals(2, capturedRequests.size());
        assertEquals("add", capturedRequests.get(0).path("tools").get(0).path("name").asText());
        assertEquals("resp_1", capturedRequests.get(1).path("previous_response_id").asText());
        assertEquals("function_call_output", capturedRequests.get(1).path("input").get(0).path("type").asText());
        assertEquals("call_1", capturedRequests.get(1).path("input").get(0).path("call_id").asText());
        assertEquals("5", capturedRequests.get(1).path("input").get(0).path("output").asText());
    }

    @Test
    void everyRequestInARunCarriesTheStandingInstructions() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("add", "Adds two numbers", null, args -> "5"));

        List<ObjectNode> capturedRequests = new ArrayList<>();
        LLMService service = new LLMService(registry, new CannedModelProvider(body -> {
                capturedRequests.add(body);
                if (capturedRequests.size() == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "output": [
                                { "type": "function_call", "call_id": "call_1", "name": "add", "arguments": "{}" }
                              ]
                            }
                            """);
                }
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "done" } ] }
                          ]
                        }
                        """);
                }));

        service.generate("What is in this repository?");

        assertEquals(2, capturedRequests.size(), "one seeded request and one chained request");
        for (ObjectNode body : capturedRequests) {
            assertEquals(LLMService.INSTRUCTIONS, body.path("instructions").asText(),
                    "every request carries the instructions; previous_response_id does not carry them forward");
        }
        assertEquals("resp_1", capturedRequests.get(1).path("previous_response_id").asText());
        assertTrue(LLMService.INSTRUCTIONS.contains("has to come from a tool result in this run"),
                "a claim about a repository, site or file needs a tool result behind it");
        assertTrue(LLMService.INSTRUCTIONS.contains("Never fill that gap"),
                "a failed or empty tool is reported, not replaced with what is usually true");
    }

    @Test
    void startWritesRunningRecordBeforeToolExecutes() throws Exception {
        Map<String, RunRecord> persisted = new HashMap<>();
        RunStore store = testStore(persisted);
        AtomicReference<ToolCallStatus> observedStatusDuringExecution = new AtomicReference<>();

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool(
                "ping",
                "Returns pong",
                null,
                args -> {
                    RunRecord saved = persisted.values().iterator().next();
                    observedStatusDuringExecution.set(saved.currentToolCalls.get(0).status());
                    return "pong";
                }
        ));

        AtomicInteger calls = new AtomicInteger();
        LLMService service = new LLMService(registry, store, new CannedModelProvider(body -> {
                if (calls.incrementAndGet() == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "output": [
                                { "type": "function_call", "call_id": "call_1", "name": "ping", "arguments": "{}" }
                              ]
                            }
                            """);
                }
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "done" } ] }
                          ]
                        }
                        """);
                }));

        RunResult result = service.start("ping");

        assertEquals(ToolCallStatus.RUNNING, observedStatusDuringExecution.get());
        assertEquals("done", result.response());
        assertEquals(RunStatus.COMPLETED, persisted.get(result.runId()).status);
    }

    @Test
    void aFailedToolCallIsRecordedAsFailedAndReachesTheModelAsAFailure() throws Exception {
        Map<String, RunRecord> persisted = new HashMap<>();
        RunStore store = testStore(persisted);

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool(
                "git_clone",
                "Clones a repository",
                null,
                args -> "Error: github.com is not on the allowlist. Allowed hosts: example.com"
        ));

        List<ObjectNode> capturedRequests = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        LLMService service = new LLMService(registry, store, new CannedModelProvider(body -> {
                capturedRequests.add(body);
                if (calls.incrementAndGet() == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "output": [
                                { "type": "function_call", "call_id": "call_1", "name": "git_clone", "arguments": "{}" }
                              ]
                            }
                            """);
                }
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "I could not clone it." } ] }
                          ]
                        }
                        """);
                }));

        RunResult result = service.start("What is in this repository?");

        String sentBack = capturedRequests.get(1).path("input").get(0).path("output").asText();
        assertTrue(sentBack.startsWith(LLMService.FAILED_TOOL_OUTPUT_PREFIX), sentBack);
        assertTrue(sentBack.contains("is not on the allowlist"), sentBack);

        RunRecord record = service.getRun(result.runId(), null);
        RunRecord.TraceEvent toolEvent = null;
        for (RunRecord.TraceEvent event : record.events) {
            if ("tool".equals(event.kind())) {
                toolEvent = event;
            }
        }
        assertNotNull(toolEvent, "the run record carries the tool call");
        assertEquals(ToolCallStatus.FAILED, toolEvent.status(), "a failed tool is not recorded as completed");
        assertEquals(RunStatus.COMPLETED, record.status, "the run finished; it was the tool that failed");
    }

    @Test
    void resumeContinuesFromSavedToolBatchWithoutReexecutingCompletedTools() throws Exception {
        Map<String, RunRecord> persisted = new HashMap<>();
        RunStore store = testStore(persisted);
        AtomicInteger firstToolRuns = new AtomicInteger(0);
        AtomicInteger secondToolRuns = new AtomicInteger(0);

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("first", "First tool", null, args -> {
            firstToolRuns.incrementAndGet();
            return "one";
        }));
        registry.register(new Tool("second", "Second tool", null, args -> {
            secondToolRuns.incrementAndGet();
            return "two";
        }));

        // Simulate a process that crashed after "first" completed and before "second" ran
        RunRecord crashed = new RunRecord("run-123", "run two tools");
        crashed.status = RunStatus.RUNNING;
        crashed.step = 1;
        crashed.lastResponseId = "resp_1";
        crashed.currentToolCalls = List.of(
                new RunRecord.ToolCall("call_1", "first", "{}", ToolCallStatus.COMPLETED, "one"),
                new RunRecord.ToolCall("call_2", "second", "{}", ToolCallStatus.PENDING, null)
        );
        store.save(crashed);

        List<ObjectNode> capturedRequests = new ArrayList<>();
        LLMService service = new LLMService(registry, store, new CannedModelProvider(body -> {
                capturedRequests.add(body);
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "one and two" } ] }
                          ]
                        }
                        """);
                }));

        RunResult resumed = service.resume("run-123");

        assertEquals("one and two", resumed.response());
        assertEquals(0, firstToolRuns.get());
        assertEquals(1, secondToolRuns.get());
        assertEquals(1, capturedRequests.size());
        assertEquals("resp_1", capturedRequests.get(0).path("previous_response_id").asText());
        assertEquals("one", capturedRequests.get(0).path("input").get(0).path("output").asText());
        assertEquals("two", capturedRequests.get(0).path("input").get(1).path("output").asText());
        assertEquals(RunStatus.COMPLETED, persisted.get("run-123").status);
    }

    @Test
    void resumeCompletedRunReturnsStoredResponseWithoutCallingOpenAi() throws Exception {
        Map<String, RunRecord> persisted = new HashMap<>();
        RunStore store = testStore(persisted);

        RunRecord done = new RunRecord("run-done", "hello");
        done.status = RunStatus.COMPLETED;
        done.finalResponse = "cached answer";
        store.save(done);

        AtomicInteger openAiCalls = new AtomicInteger(0);
        LLMService service = new LLMService(new ToolRegistry(), store, new CannedModelProvider(body -> {
                openAiCalls.incrementAndGet();
                throw new AssertionError("Should not call OpenAI for completed run");}));

        RunResult result = service.resume("run-done");

        assertEquals("run-done", result.runId());
        assertEquals("cached answer", result.response());
        assertEquals(0, openAiCalls.get());
    }

    @Test
    void resumeWithoutRetryFlagRefusesToRerunInterruptedTool() {
        Map<String, RunRecord> persisted = new HashMap<>();
        RunStore store = testStore(persisted);
        AtomicInteger toolRuns = new AtomicInteger(0);

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("charge", "Charges card", null, args -> {
            toolRuns.incrementAndGet();
            return "charged";
        }));

        RunRecord interrupted = new RunRecord("run-interrupted", "charge user");
        interrupted.status = RunStatus.RUNNING;
        interrupted.step = 1;
        interrupted.lastResponseId = "resp_1";
        interrupted.currentToolCalls = List.of(
                new RunRecord.ToolCall("call_1", "charge", "{}", ToolCallStatus.RUNNING, null)
        );
        store.save(interrupted);

        LLMService service = new LLMService(registry, store, new CannedModelProvider(body -> {
            throw new IllegalStateException("no model call expected: the run stops on the interrupted tool call");
        }));

        assertThrows(IllegalStateException.class, () -> service.resume("run-interrupted"));
        assertEquals(0, toolRuns.get());
        assertEquals(RunStatus.FAILED, persisted.get("run-interrupted").status);
        assertEquals(ToolCallStatus.RUNNING, persisted.get("run-interrupted").currentToolCalls.get(0).status());
    }

    @Test
    void resumeWithRetryFlagRerunsInterruptedToolAndCompletes() throws Exception {
        Map<String, RunRecord> persisted = new HashMap<>();
        RunStore store = testStore(persisted);
        AtomicInteger toolRuns = new AtomicInteger(0);

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("charge", "Charges card", null, args -> {
            toolRuns.incrementAndGet();
            return "charged";
        }));

        RunRecord interrupted = new RunRecord("run-retry", "charge user");
        interrupted.status = RunStatus.RUNNING;
        interrupted.step = 1;
        interrupted.lastResponseId = "resp_1";
        interrupted.currentToolCalls = List.of(
                new RunRecord.ToolCall("call_1", "charge", "{}", ToolCallStatus.RUNNING, null)
        );
        store.save(interrupted);

        AtomicInteger calls = new AtomicInteger();
        LLMService service = new LLMService(registry, store, new CannedModelProvider(body -> {
                        return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "completed after retry" } ] }
                          ]
                        }
                        """);
                }));

        RunResult result = service.resume("run-retry", true);

        assertEquals(1, toolRuns.get());
        assertEquals("completed after retry", result.response());
        assertEquals(RunStatus.COMPLETED, persisted.get("run-retry").status);
    }

    @Test
    void fileRunStoreSurvivesServiceRestartAndResumes(@TempDir Path tempDir) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        AtomicInteger addCalls = new AtomicInteger(0);
        registry.register(new Tool("add", "Adds numbers", null, args -> {
            addCalls.incrementAndGet();
            return "5";
        }));

        FileRunStore storeBeforeRestart = new FileRunStore(tempDir);
        AtomicInteger calls = new AtomicInteger();
        LLMService crashedService = new LLMService(registry, storeBeforeRestart, new CannedModelProvider(body -> {
                if (calls.incrementAndGet() == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "output": [
                                { "type": "function_call", "call_id": "call_1", "name": "add", "arguments": "{}" }
                              ]
                            }
                            """);
                }
                throw new RuntimeException("Simulated process crash before second OpenAI response");}));

        assertThrows(RuntimeException.class, () -> crashedService.start("Add 2 and 3"));
        assertEquals(1, addCalls.get());

        // Simulate a brand-new JVM/service instance reading from the same directory
        FileRunStore storeAfterRestart = new FileRunStore(tempDir);
        String savedRunId;
        try (var files = java.nio.file.Files.list(tempDir)) {
            savedRunId = files
                    .filter(path -> path.getFileName().toString().endsWith(".json"))
                    .findFirst()
                    .orElseThrow()
                    .getFileName()
                    .toString()
                    .replace(".json", "");
        }

        LLMService restartedService = new LLMService(registry, storeAfterRestart, new CannedModelProvider(body -> {
                assertEquals("resp_1", body.path("previous_response_id").asText());
                assertEquals("5", body.path("input").get(0).path("output").asText());
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "The sum is 5" } ] }
                          ]
                        }
                        """);
                }));

        RunResult resumed = restartedService.resume(savedRunId);

        assertEquals("The sum is 5", resumed.response());
        assertEquals(1, addCalls.get());
        assertEquals(RunStatus.COMPLETED, storeAfterRestart.load(savedRunId).orElseThrow().status);
    }

    @Test
    void passesRunIdIntoToolContext() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        AtomicReference<String> seenRunId = new AtomicReference<>();
        registry.register(new Tool("inspect_ctx", "Captures runId", null, (ctx, args) -> {
            seenRunId.set(ctx.runId());
            return "ok";
        }));

        AtomicInteger calls = new AtomicInteger();
        LLMService service = new LLMService(registry, testStore(new HashMap<>()), new CannedModelProvider(body -> {
                if (calls.incrementAndGet() == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "output": [
                                { "type": "function_call", "call_id": "call_1", "name": "inspect_ctx", "arguments": "{}" }
                              ]
                            }
                            """);
                }
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "done" } ] }
                          ]
                        }
                        """);
                }));

        RunResult result = service.start("run-ctx-99", "check context");

        assertEquals("run-ctx-99", seenRunId.get());
        assertEquals("done", result.response());
    }

    @Test
    void passesSameWorkspaceAcrossStepsAndPortableResume(@TempDir Path tempDir) throws Exception {
        Path workspacesRoot = tempDir.resolve("workspaces");
        Path runsDir = tempDir.resolve("runs");
        List<Path> seenWorkspaces = new ArrayList<>();

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("sandbox_op", "Uses workspace", null, (ctx, args) -> {
            seenWorkspaces.add(ctx.workspace());
            return "ok";
        }));

        FileRunStore storeBeforeCrash = new FileRunStore(runsDir);
        AtomicInteger calls = new AtomicInteger();
        LLMService crashingService = new LLMService(registry, storeBeforeCrash, new RunEventBus(), new WorkspaceManager(workspacesRoot), null, new CannedModelProvider(body -> {
                if (calls.incrementAndGet() == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "output": [
                                { "type": "function_call", "call_id": "call_1", "name": "sandbox_op", "arguments": "{}" }
                              ]
                            }
                            """);
                }
                throw new RuntimeException("Crash before step 2");}));

        assertThrows(RuntimeException.class, () -> crashingService.start("run-box", "create file"));
        assertEquals(null, storeBeforeCrash.load("run-box").orElseThrow().containerId,
                "durable RunRecord should not depend on containerId");

        FileRunStore storeAfterRestart = new FileRunStore(runsDir);
        AtomicInteger resumedCalls = new AtomicInteger();
        LLMService resumedService = new LLMService(registry, storeAfterRestart, new RunEventBus(), new WorkspaceManager(workspacesRoot), null, new CannedModelProvider(body -> {
                if (resumedCalls.incrementAndGet() == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_2",
                              "output": [
                                { "type": "function_call", "call_id": "call_2", "name": "sandbox_op", "arguments": "{}" }
                              ]
                            }
                            """);
                }
                return mapper.readTree("""
                        {
                          "id": "resp_3",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "all set" } ] }
                          ]
                        }
                        """);
                }));

        RunResult result = resumedService.resume("run-box");

        assertEquals("all set", result.response());
        RunRecord resumed = storeAfterRestart.load("run-box").orElseThrow();
        assertEquals(
                storeBeforeCrash.load("run-box").orElseThrow().conversationId,
                resumed.conversationId,
                "the resumed run must still know which conversation it belongs to"
        );
        Path expectedWorkspace = workspacesRoot.toAbsolutePath().normalize()
                .resolve("conversations")
                .resolve(resumed.conversationId);
        assertEquals(List.of(expectedWorkspace, expectedWorkspace), seenWorkspaces);
    }

    @Test
    void concurrentResumeOnSameRunIdRejectsSecondExecution(@TempDir Path tempDir) throws Exception {
        FileRunStore store = new FileRunStore(tempDir);
        AtomicInteger toolRuns = new AtomicInteger(0);
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("work", "Does work", null, args -> {
            toolRuns.incrementAndGet();
            return "ok";
        }));

        RunRecord pending = new RunRecord("run-concurrent", "do work");
        pending.status = RunStatus.RUNNING;
        pending.step = 1;
        pending.lastResponseId = "resp_1";
        pending.currentToolCalls = List.of(
                new RunRecord.ToolCall("call_1", "work", "{}", ToolCallStatus.PENDING, null)
        );
        store.save(pending);

        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);

        LLMService service = new LLMService(registry, store, new CannedModelProvider(body -> {
                inFlight.countDown();assertTrue(allowFinish.await(5, TimeUnit.SECONDS));
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "finished once" } ] }
                          ]
                        }
                        """);
                }));

        CompletableFuture<RunResult> first = service.resumeAsync("run-concurrent");
        assertTrue(inFlight.await(5, TimeUnit.SECONDS));

        CompletionException duplicateError = assertThrows(
                CompletionException.class,
                () -> service.resumeAsync("run-concurrent").join()
        );
        assertTrue(duplicateError.getCause() instanceof IllegalStateException);

        allowFinish.countDown();
        RunResult result = first.get(5, TimeUnit.SECONDS);

        assertEquals("finished once", result.response());
        assertEquals(1, toolRuns.get());
        assertEquals(RunStatus.COMPLETED, store.load("run-concurrent").orElseThrow().status);
    }

    @Test
    void rejectsWhenSemaphoreFullAndReleasesOnFinish() throws Exception {
        Map<String, RunRecord> backing = new HashMap<>();
        RunStore store = testStore(backing);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);

        LLMService service = new LLMService(new ToolRegistry(), store, 1, new CannedModelProvider(body -> {
                entered.countDown();assertTrue(allowFinish.await(5, TimeUnit.SECONDS));
                return mapper.readTree("""
                        {
                          "id": "resp_1",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "ok" } ] }
                          ]
                        }
                        """);
                }));

        service.configureQueue(0, Duration.ofSeconds(1));
        CompletableFuture<RunResult> first = service.startAsync("run-1", "hi");
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        CompletableFuture<RunResult> rejected = service.startAsync("run-2", "hi");
        assertTrue(rejected.isCompletedExceptionally());
        CompletionException capErr = assertThrows(CompletionException.class, rejected::join);
        assertTrue(capErr.getCause() instanceof CapacityException);
        assertEquals(RunAdmission.DEFAULT_RETRY_AFTER_SECONDS, ((CapacityException) capErr.getCause()).retryAfterSeconds());
        assertTrue(store.load("run-2").isEmpty(), "Rejected run must not persist a record");

        allowFinish.countDown();
        assertEquals("ok", first.get(5, TimeUnit.SECONDS).response());

        RunResult third = service.startAsync("run-3", "hi").get(5, TimeUnit.SECONDS);
        assertEquals("ok", third.response());
    }

    @Test
    void aFullRunLimitQueuesTheNextRunsInOrderAndRefusesPastTheQueueLimit() throws Exception {
        RunStore store = testStore(new HashMap<>());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());

        LLMService service = new LLMService(new ToolRegistry(), store, 1, new CannedModelProvider(body -> {
                // One run at a time, so the order the model is called in is the order the queue// dispatched in. Completion order would be a race between two threads and is not
                // what arrival order means.
                String bodyText = body.toString();
                if (bodyText.contains("queued-two")) {
                    order.add("run-2");
                } else if (bodyText.contains("queued-three")) {
                    order.add("run-3");
                }
                entered.countDown();
                assertTrue(allowFinish.await(5, TimeUnit.SECONDS));
                return mapper.readTree("""
                        { "id": "resp_1", "output": [
                          { "type": "message", "content": [ { "type": "output_text", "text": "ok" } ] } ] }
                        """);
                }));
        service.configureQueue(2, Duration.ofSeconds(10));

        CompletableFuture<RunResult> first = service.startAsync("run-1", "first-one");
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertEquals(1, service.activeRuns());
        assertEquals(0, service.queueDepth());

        CompletableFuture<RunResult> second = service.startAsync("run-2", "queued-two");
        CompletableFuture<RunResult> third = service.startAsync("run-3", "queued-three");
        assertEquals(2, service.queueDepth());
        assertFalse(second.isDone());

        CompletableFuture<RunResult> refused = service.startAsync("run-4", "refused");
        CompletionException full = assertThrows(CompletionException.class, refused::join);
        assertTrue(full.getCause() instanceof CapacityException);
        assertTrue(full.getCause().getMessage().contains("queue is full"), full.getCause().getMessage());
        assertEquals(2, service.queueDepth(), "a refused run does not take a queue place");
        assertTrue(store.load("run-4").isEmpty());

        // The slot is held a moment longer before it is handed over, so the wait the queued runs
        // report is well clear of the millisecond the figure is rounded to. This is what makes the
        // two assertions below about the queue and not about how fast the assertions above ran.
        Thread.sleep(20L);
        allowFinish.countDown();
        assertEquals("ok", first.get(5, TimeUnit.SECONDS).response());
        assertEquals("ok", second.get(5, TimeUnit.SECONDS).response());
        assertEquals("ok", third.get(5, TimeUnit.SECONDS).response());
        assertEquals(0, service.queueDepth());
        assertEquals(0, service.activeRuns());
        assertEquals(List.of("run-2", "run-3"), order, "queued runs start in arrival order");
        // What the queue promises: the run that was admitted at once did not wait, and the runs that
        // queued behind it did. The two queued waits are not compared against each other: which of
        // them the semaphore wakes first is the scheduler's call, so that comparison was a test of
        // the machine rather than of the queue.
        assertEquals(0L, store.load("run-1").orElseThrow().queueWaitMs, "a run that started at once did not wait");
        assertTrue(store.load("run-2").orElseThrow().queueWaitMs > 0L,
                "the first run behind the slot reports the wait it did");
        assertTrue(store.load("run-3").orElseThrow().queueWaitMs > 0L,
                "the second run behind the slot reports the wait it did");
    }

    @Test
    void aQueuedRunThatWaitsPastTheQueueWaitIsRefusedAndLeavesTheQueue() throws Exception {
        RunStore store = testStore(new HashMap<>());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);

        LLMService service = new LLMService(new ToolRegistry(), store, 1, new CannedModelProvider(body -> {
                entered.countDown();assertTrue(allowFinish.await(5, TimeUnit.SECONDS));
                return mapper.readTree("""
                        { "id": "resp_1", "output": [
                          { "type": "message", "content": [ { "type": "output_text", "text": "ok" } ] } ] }
                        """);
                }));
        service.configureQueue(4, Duration.ofMillis(300));

        CompletableFuture<RunResult> first = service.startAsync("run-1", "hi");
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        CompletableFuture<RunResult> waiter = service.startAsync("run-2", "hi");
        assertEquals(1, service.queueDepth());

        java.util.concurrent.ExecutionException timedOut = assertThrows(
                java.util.concurrent.ExecutionException.class, () -> waiter.get(5, TimeUnit.SECONDS));
        assertTrue(timedOut.getCause() instanceof CapacityException, String.valueOf(timedOut.getCause()));
        assertTrue(timedOut.getCause().getMessage().contains("run queue"), timedOut.getCause().getMessage());
        assertEquals(0, service.queueDepth());
        assertTrue(store.load("run-2").isEmpty());

        allowFinish.countDown();
        assertEquals("ok", first.get(5, TimeUnit.SECONDS).response());
    }

    private static String sse(String type, String json) {
        return "event: " + type + "\ndata: " + json + "\n\n";
    }

    private LLMService streamingService(RunStore store, String body, int status) {
        OpenAiModelProvider model = new OpenAiModelProvider(null, "test-key", "test-model", null, millis -> {}, () -> 0.5) {
            @Override
            protected HttpResponse<InputStream> sendStreamingRequest(HttpRequest request) {
                return new StubStreamResponse(request, status, body);
            }
        };
        LLMService service = new LLMService(new ToolRegistry(), store, 1, model);
        service.enableModelStreaming(true);
        return service;
    }

    @Test
    void streamsTextAndReasoningAsTheyArriveAndReturnsTheFinishedResponse() throws Exception {
        String stream = sse("response.created", "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_1\"}}")
                + sse("response.reasoning_summary_text.delta", "{\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"checking\"}")
                + sse("response.output_text.delta", "{\"type\":\"response.output_text.delta\",\"delta\":\"Hel\"}")
                + sse("response.output_text.delta", "{\"type\":\"response.output_text.delta\",\"delta\":\"lo\"}")
                + sse("response.completed", "{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"Hello\"}]}],\"usage\":{\"input_tokens\":3,\"output_tokens\":2}}}");
        RunStore store = testStore(new HashMap<>());
        LLMService service = streamingService(store, stream, 200);
        List<String> seen = java.util.Collections.synchronizedList(new ArrayList<>());
        service.subscribeDeltas("run-s", (kind, text) -> seen.add(kind + ":" + text));

        RunResult result = service.start("run-s", "hi");

        assertEquals("Hello", result.response());
        assertEquals(List.of("reasoning:checking", "text:Hel", "text:lo"), seen);
        assertEquals(RunStatus.COMPLETED, store.load("run-s").orElseThrow().status);
        RunRecord streamed = store.load("run-s").orElseThrow();
        assertTrue(streamed.firstModelTokenAt > 0L, "the first streamed token is stamped on the run");
        assertTrue(streamed.firstModelTokenAt >= streamed.firstModelCallAt,
                "the first token cannot arrive before the call that asked for it");
    }

    @Test
    void aStreamThatFailsOrEndsEarlyFailsTheRunInsteadOfReturningAHalfAnswer() {
        String failed = sse("response.output_text.delta", "{\"type\":\"response.output_text.delta\",\"delta\":\"par\"}")
                + sse("response.failed", "{\"type\":\"response.failed\",\"response\":{\"error\":{\"message\":\"server had an error\"}}}");
        RunStore failedStore = testStore(new HashMap<>());
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> streamingService(failedStore, failed, 200).start("run-f", "hi"));
        assertTrue(failure.getMessage().contains("server had an error"), failure.getMessage());
        assertEquals(RunStatus.FAILED, failedStore.load("run-f").orElseThrow().status);

        String cutOff = sse("response.output_text.delta", "{\"type\":\"response.output_text.delta\",\"delta\":\"par\"}");
        RunStore cutStore = testStore(new HashMap<>());
        RuntimeException ended = assertThrows(RuntimeException.class,
                () -> streamingService(cutStore, cutOff, 200).start("run-c", "hi"));
        assertTrue(ended.getMessage().contains("ended without a completed response"), ended.getMessage());
        assertEquals(RunStatus.FAILED, cutStore.load("run-c").orElseThrow().status);
    }

    @Test
    void aNonRetryableErrorStatusOnAStreamIsReportedWithItsBody() {
        RunStore store = testStore(new HashMap<>());
        RuntimeException error = assertThrows(RuntimeException.class,
                () -> streamingService(store, "{\"error\":{\"message\":\"bad key\"}}", 401).start("run-e", "hi"));
        assertTrue(error.getMessage().contains("401") && error.getMessage().contains("bad key"), error.getMessage());
    }

    @Test
    void retriesTransientStatusesWithJitteredBackoffAndHonorsRetryAfter() throws Exception {
        Queue<StubResponseSpec> responses = new ArrayDeque<>(List.of(
                new StubResponseSpec(429, "{\"error\":\"rate\"}", Map.of("Retry-After", List.of("1"))),
                new StubResponseSpec(500, "{\"error\":\"ise\"}", Map.of()),
                new StubResponseSpec(502, "{\"error\":\"bad gateway\"}", Map.of()),
                new StubResponseSpec(200, """
                        {
                          "id": "resp_ok",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "recovered" } ] }
                          ]
                        }
                        """, Map.of())
        ));
        List<Long> sleeps = new ArrayList<>();
        AtomicInteger attempts = new AtomicInteger(0);

        LLMService service = new LLMService(
                new ToolRegistry(),
                testStore(new HashMap<>()),
                new RunEventBus(),
                null,
                null,
                new InMemoryConversationStore(),
                2,
                12,
                Duration.ofMinutes(5),
                Clock.systemUTC(),
                new OpenAiModelProvider(new StubHttpClient(responses, attempts), "test-key", "test-model", null, sleeps::add, () -> 0.5)
        );

        RunResult result = service.start("run-retry", "hello");
        assertEquals("recovered", result.response());
        assertEquals(4, attempts.get());
        assertEquals(List.of(1000L, 750L, 1500L), sleeps);
    }

    @Test
    void stopsAfterThreeRetriesAndDoesNotRetry400() throws Exception {
        Queue<StubResponseSpec> fiveOhThrees = new ArrayDeque<>(List.of(
                new StubResponseSpec(503, "busy-1", Map.of()),
                new StubResponseSpec(503, "busy-2", Map.of()),
                new StubResponseSpec(503, "busy-3", Map.of()),
                new StubResponseSpec(503, "busy-4", Map.of())
        ));
        List<Long> sleeps = new ArrayList<>();
        AtomicInteger attempts503 = new AtomicInteger(0);
        LLMService retryExhaustedService = new LLMService(
                new ToolRegistry(),
                testStore(new HashMap<>()),
                new RunEventBus(),
                null,
                null,
                new InMemoryConversationStore(),
                2,
                12,
                Duration.ofMinutes(5),
                Clock.systemUTC(),
                new OpenAiModelProvider(new StubHttpClient(fiveOhThrees, attempts503), "test-key", "test-model", null, sleeps::add, () -> 0.0)
        );

        RuntimeException err503 = assertThrows(RuntimeException.class,
                () -> retryExhaustedService.start("run-503", "hello"));
        assertTrue(err503.getMessage().contains("OpenAI API error (503): busy-4"));
        assertEquals(4, attempts503.get());
        assertEquals(List.of(250L, 500L, 1000L), sleeps);

        Queue<StubResponseSpec> fourHundreds = new ArrayDeque<>(List.of(
                new StubResponseSpec(400, "bad-request", Map.of())
        ));
        List<Long> noSleeps = new ArrayList<>();
        AtomicInteger attempts400 = new AtomicInteger(0);
        LLMService fastFailService = new LLMService(
                new ToolRegistry(),
                testStore(new HashMap<>()),
                new RunEventBus(),
                null,
                null,
                new InMemoryConversationStore(),
                2,
                12,
                Duration.ofMinutes(5),
                Clock.systemUTC(),
                new OpenAiModelProvider(new StubHttpClient(fourHundreds, attempts400), "test-key", "test-model", null, noSleeps::add, () -> 0.5)
        );

        RuntimeException err400 = assertThrows(RuntimeException.class,
                () -> fastFailService.start("run-400", "hello"));
        assertTrue(err400.getMessage().contains("OpenAI API error (400): bad-request"));
        assertEquals(1, attempts400.get());
        assertTrue(noSleeps.isEmpty());
    }

    @Test
    void streamsStdoutEventsAndPersistsViaAppendOnlyLog(@TempDir Path tempDir) throws Exception {
        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        AtomicInteger saveCount = new AtomicInteger(0);
        List<RunRecord.TraceEvent> appended = new ArrayList<>();
        RunStore trackingStore = new RunStore() {
            @Override public void save(RunRecord record) {
                saveCount.incrementAndGet();
                store.save(record);
            }
            @Override public void appendEvent(String runId, RunRecord.TraceEvent event) {
                appended.add(event);
                store.appendEvent(runId, event);
            }
            @Override public Optional<RunRecord> load(String runId) { return store.load(runId); }
            @Override public RunLock acquireLock(String runId) { return store.acquireLock(runId); }
        };

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("run_command", "Streams", null, (ctx, args) -> {
            ctx.execution().onOutputChunk().accept("line 1\n");
            ctx.execution().onOutputChunk().accept("line 2\n");
            return "exit_code: 0\nline 1\nline 2\n";
        }));

        AtomicInteger calls = new AtomicInteger();
        LLMService service = new LLMService(registry, trackingStore, new RunEventBus(), new WorkspaceManager(tempDir.resolve("workspaces")), null, new CannedModelProvider(body -> {
                if (calls.incrementAndGet() == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "usage": { "input_tokens": 10, "output_tokens": 5 },
                              "output": [
                                { "type": "function_call", "call_id": "c1", "name": "run_command", "arguments": "{\\"command\\":\\"echo hi\\"}" }
                              ]
                            }
                            """);
                }
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "usage": { "input_tokens": 12, "output_tokens": 8 },
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "done" } ] }
                          ]
                        }
                        """);
                }));

        RunResult result = service.start("run-stream", "stream please");
        assertEquals("done", result.response());
        // Initial start, RUNNING step save, tool RUNNING, tool COMPLETED, final COMPLETED = 5 state saves,
        // while step/request/stdout/message events went exclusively through appendEvent.
        assertEquals(5, saveCount.get());
        assertTrue(appended.stream().anyMatch(ev -> "stdout".equals(ev.kind()) && ev.meta().contains("line 1")));
        RunRecord reloaded = store.load("run-stream").orElseThrow();
        assertEquals(35, reloaded.totalTokens);
        assertTrue(reloaded.events.stream().anyMatch(ev -> "stdout".equals(ev.kind())));
        List<String> nonStdoutIds = reloaded.events.stream()
                .map(RunRecord.TraceEvent::id)
                .filter(id -> !id.startsWith("ev-stdout-"))
                .toList();
        assertEquals(List.of("ev-step-1", "ev-req-1", "ev-tool-c1", "ev-step-2", "ev-req-2", "ev-msg-2"), nonStdoutIds);
        assertTrue(reloaded.events.stream()
                .filter(ev -> "stdout".equals(ev.kind()))
                .allMatch(ev -> ev.id().startsWith("ev-stdout-c1-")));
    }

    @Test
    void cancelsInFlightRunAndInvokesCancelHook(@TempDir Path tempDir) throws Exception {
        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        CountDownLatch inTool = new CountDownLatch(1);
        CountDownLatch killTriggered = new CountDownLatch(1);
        List<String> releasedRuns = new ArrayList<>();

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("run_command", "Blocks until cancelled", null, (ctx, args) -> {
            ctx.execution().onCancelHook().accept(killTriggered::countDown);
            inTool.countDown();
            try {
                assertTrue(killTriggered.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "Command cancelled";
        }));

        SandboxExecutor fakeExec = new SandboxExecutor() {
            @Override public ExecutionResult execute(SandboxExecutor.Request request) {
                return new ExecutionResult(0, "", false);
            }
            @Override public void release(String runId) { releasedRuns.add(runId); }
            @Override public int sweepOrphans(java.util.Set<String> liveRunIds) { return 0; }
        };

        LLMService service = new LLMService(registry, store, new RunEventBus(), new WorkspaceManager(tempDir.resolve("workspaces")), fakeExec, new CannedModelProvider(body -> {
                        return mapper.readTree("""
                        {
                          "id": "resp_1",
                          "output": [
                            { "type": "function_call", "call_id": "c1", "name": "run_command", "arguments": "{\\"command\\":\\"sleep 60\\"}" }
                          ]
                        }
                        """);
                }));

        CompletableFuture<RunResult> future = service.startAsync("run-cancel-1", "hang", "user-a");
        assertTrue(inTool.await(5, TimeUnit.SECONDS));

        assertThrows(SecurityException.class, () -> service.cancelRun("run-cancel-1", "other-user"));
        RunRecord cancelAck = service.cancelRun("run-cancel-1", "user-a");
        assertEquals(RunStatus.CANCELLED, cancelAck.status);

        CompletionException err = assertThrows(CompletionException.class, future::join);
        assertTrue(err.getCause() instanceof CancellationException);
        assertEquals(RunStatus.CANCELLED, store.load("run-cancel-1").orElseThrow().status);
        assertTrue(releasedRuns.contains("run-cancel-1"));
    }

    @Test
    void aCancelledRunIsOnDiskBeforeTheResponse(@TempDir Path tempDir) throws Exception {
        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        CountDownLatch inTool = new CountDownLatch(1);
        CountDownLatch letGo = new CountDownLatch(1);

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("run_command", "Ignores cancellation", null, (ctx, args) -> {
            // No cancel hook: this tool keeps running whatever the cancel flag says, so the run
            // thread cannot reach a checkpoint and cannot save anything of its own.
            inTool.countDown();
            try {
                assertTrue(letGo.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "Command finished anyway";
        }));

        SandboxExecutor fakeExec = new SandboxExecutor() {
            @Override public ExecutionResult execute(SandboxExecutor.Request request) {
                return new ExecutionResult(0, "", false);
            }
            @Override public void release(String runId) {}
            @Override public int sweepOrphans(java.util.Set<String> liveRunIds) { return 0; }
        };

        LLMService service = new LLMService(registry, store, new RunEventBus(), new WorkspaceManager(tempDir.resolve("workspaces")), fakeExec, new CannedModelProvider(body -> {
                        return mapper.readTree("""
                        {
                          "id": "resp_1",
                          "output": [
                            { "type": "function_call", "call_id": "c1", "name": "run_command", "arguments": "{\\"command\\":\\"sleep 60\\"}" }
                          ]
                        }
                        """);
                }));

        CompletableFuture<RunResult> future = service.startAsync("run-cancel-2", "hang", "user-a");
        assertTrue(inTool.await(5, TimeUnit.SECONDS));

        RunRecord cancelAck = service.cancelRun("run-cancel-2", "user-a");

        assertEquals(RunStatus.CANCELLED, cancelAck.status);
        RunRecord stored = store.load("run-cancel-2").orElseThrow();
        assertEquals(RunStatus.CANCELLED, stored.status,
                "the answer must not say cancelled while the disk still says running");
        assertTrue(stored.endedAt > 0, "a cancelled record carries when it ended");

        letGo.countDown();
        assertThrows(CompletionException.class, future::join);
    }

    @Test
    void theModelNameComesFromConfigNotALiteral() throws Exception {
        List<String> models = new ArrayList<>();
        LLMService service = new LLMService(new ToolRegistry(), new CannedModelProvider("a-reasoning-model", null, body -> {
                models.add(body.path("model").asText());
                return mapper.readTree("""
                        { "id": "resp_1", "output": [
                          { "type": "message", "content": [ { "type": "output_text", "text": "ok" } ] } ] }
                        """);
                }));

        assertEquals("ok", service.startAsync("run-model", "hi", "user-a").get(5, TimeUnit.SECONDS).response());
        assertEquals(List.of("a-reasoning-model"), models, "the request carries the configured model, not a literal");
    }

    @Test
    void theRequestAsksForAReasoningSummaryWhenAnEffortIsSet() throws Exception {
        List<JsonNode> bodies = new ArrayList<>();
        LLMService service = new LLMService(new ToolRegistry(), new CannedModelProvider("test-model", "low", body -> {
                bodies.add(body.deepCopy());
                return mapper.readTree("""
                        { "id": "resp_1", "output": [
                          { "type": "message", "content": [ { "type": "output_text", "text": "ok" } ] } ] }
                        """);
                }));

        assertEquals("ok", service.startAsync("run-reasoning", "hi", "user-a").get(5, TimeUnit.SECONDS).response());
        assertEquals("low", bodies.get(0).path("reasoning").path("effort").asText(),
                "the request carries the configured reasoning effort");
        assertEquals("auto", bodies.get(0).path("reasoning").path("summary").asText(),
                "without a summary the API sends no reasoning to stream");
    }

    @Test
    void theRequestSaysNothingAboutReasoningWhenNoEffortIsSet() throws Exception {
        List<JsonNode> bodies = new ArrayList<>();
        LLMService service = new LLMService(new ToolRegistry(), new CannedModelProvider("test-model", null, body -> {
                bodies.add(body.deepCopy());
                return mapper.readTree("""
                        { "id": "resp_1", "output": [
                          { "type": "message", "content": [ { "type": "output_text", "text": "ok" } ] } ] }
                        """);
                }));

        assertEquals("ok", service.startAsync("run-noreasoning", "hi", "user-a").get(5, TimeUnit.SECONDS).response());
        assertFalse(bodies.get(0).has("reasoning"),
                "a model that cannot reason must not be sent a reasoning block");
    }

    @Test
    void theSandboxThatRunsNothingFailsACommandInsteadOfReportingSuccess() {
        SandboxExecutor noop = LLMService.noopSandboxExecutor();

        UnsupportedOperationException error = assertThrows(
                UnsupportedOperationException.class,
                () -> noop.execute(SandboxExecutor.Request.of("run-1", Path.of("."), "ls", Duration.ofSeconds(1))),
                "a command that never ran must not come back as exit code 0");

        assertTrue(error.getMessage().contains("no sandbox executor"), error.getMessage());
        assertEquals(0, noop.sweepOrphans(java.util.Set.of()), "there is nothing to sweep");
    }

    @Test
    void failsWhenWallClockBudgetExpires(@TempDir Path tempDir) throws Exception {
        AtomicLong now = new AtomicLong(10_000L);
        Clock mutableClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(now.get()); }
            @Override public long millis() { return now.get(); }
        };

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("work", "Advances clock past wall budget", null, (ctx, args) -> {
            now.addAndGet(15_000L);
            return "ok";
        }));

        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        LLMService service = new LLMService(
                registry,
                store,
                new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")),
                null,
                new InMemoryConversationStore(),
                2,
                12,
                Duration.ofSeconds(10),
                mutableClock,
                new CannedModelProvider(body -> {

                return mapper.readTree("""
                        {
                          "id": "resp_1",
                          "output": [
                            { "type": "function_call", "call_id": "c1", "name": "work", "arguments": "{}" }
                          ]
                        }
                        """);
                })
        );

        RuntimeException err = assertThrows(RuntimeException.class, () -> service.start("run-wall", "loop"));
        assertTrue(err.getMessage().contains("wall-clock limit"));
        assertEquals(RunStatus.FAILED, store.load("run-wall").orElseThrow().status);
    }

    @Test
    void recordsAdmissionTheFirstModelCallTheFirstToolCallAndSandboxReady(@TempDir Path tempDir) throws Exception {
        AtomicLong now = new AtomicLong(1_000L);
        Clock mutableClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(now.get()); }
            @Override public long millis() { return now.get(); }
        };

        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        AtomicReference<String> reportedContainer = new AtomicReference<>();
        SandboxExecutor fakeSandbox = new SandboxExecutor() {
            @Override
            public ExecutionResult execute(SandboxExecutor.Request request) {
                // A container takes a moment to exist, and that moment is what startup is made of.
                now.addAndGet(400L);
                reportedContainer.set("theharness-" + request.runId());
                request.onSandboxReady().accept(reportedContainer.get());
                return new ExecutionResult(0, "ok", false);
            }

            @Override public void release(String runId) {}
            @Override public int sweepOrphans(java.util.Set<String> liveRunIds) { return 0; }
        };

        ToolRegistry registry = new ToolRegistry();
        registry.register(DockerCommandTool.create(com.agent.app.tools.SandboxSpec.defaults(), fakeSandbox, workspaces));

        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        AtomicInteger calls = new AtomicInteger();
        LLMService service = new LLMService(
                registry,
                store,
                new RunEventBus(),
                workspaces,
                fakeSandbox,
                new InMemoryConversationStore(),
                2,
                12,
                Duration.ofMinutes(5),
                mutableClock,
                new CannedModelProvider(body -> {

                now.addAndGet(100L);
                return calls.incrementAndGet() == 1
                        ? mapper.readTree("""
                                {
                                  "id": "resp_1",
                                  "output": [
                                    { "type": "function_call", "call_id": "c1", "name": "run_command", "arguments": "{\\"command\\":\\"ls\\"}" }
                                  ]
                                }
                                """)
                        : mapper.readTree("""
                                {
                                  "id": "resp_2",
                                  "output": [
                                    { "type": "message", "content": [ { "type": "output_text", "text": "done" } ] }
                                  ]
                                }
                                """);
                })
        );

        service.start("run-timed", "go");

        RunRecord record = store.load("run-timed").orElseThrow();
        assertEquals(1_000L, record.admittedAt, "admission is stamped before the first model call");
        assertEquals(1_000L, record.firstModelCallAt);
        assertEquals(1_100L, record.firstToolCallAt, "the tool starts after the model call returns");
        assertEquals(1_500L, record.sandboxReadyAt, "the sandbox reports ready once the container exists");
        assertEquals("theharness-run-timed", reportedContainer.get());
        assertTrue(record.sandboxReadyAt >= record.admittedAt);
    }

    @Test
    void leavesTheSandboxTimeUnsetOnARunThatNeverCallsATool(@TempDir Path tempDir) throws Exception {
        AtomicLong now = new AtomicLong(5_000L);
        Clock mutableClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(now.get()); }
            @Override public long millis() { return now.get(); }
        };

        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        LLMService service = new LLMService(
                new ToolRegistry(),
                store,
                new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")),
                null,
                new InMemoryConversationStore(),
                2,
                12,
                Duration.ofMinutes(5),
                mutableClock,
                new CannedModelProvider(body -> {

                now.addAndGet(40L);
                return mapper.readTree("""
                        {
                          "id": "resp_1",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "hi" } ] }
                          ]
                        }
                        """);
                })
        );

        service.start("run-plain", "hi");

        RunRecord record = store.load("run-plain").orElseThrow();
        assertEquals(5_000L, record.admittedAt);
        assertEquals(5_000L, record.firstModelCallAt);
        assertEquals(0L, record.sandboxReadyAt, "no container was made, so there is no startup to report");
        assertEquals(0L, record.firstToolCallAt);
        assertEquals(0L, record.firstModelTokenAt, "nothing streamed, so there is no first-token time to report");
    }

    @Test
    void stampsEveryTraceEventWithTheClockTimeItHappened(@TempDir Path tempDir) throws Exception {
        AtomicLong now = new AtomicLong(1_000L);
        Clock mutableClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(now.get()); }
            @Override public long millis() { return now.get(); }
        };

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("shell", "Pretends to run a command", null, (ctx, args) -> {
            now.addAndGet(250L);
            return "exit_code: 0";
        }));

        FileRunStore store = new FileRunStore(tempDir.resolve("runs"));
        AtomicInteger calls = new AtomicInteger();
        LLMService service = new LLMService(
                registry,
                store,
                new RunEventBus(),
                new WorkspaceManager(tempDir.resolve("workspaces")),
                null,
                new InMemoryConversationStore(),
                2,
                12,
                Duration.ofMinutes(5),
                mutableClock,
                new CannedModelProvider(body -> {

                now.addAndGet(100L);
                return calls.incrementAndGet() == 1
                        ? mapper.readTree("""
                                {
                                  "id": "resp_1",
                                  "output": [
                                    { "type": "function_call", "call_id": "c1", "name": "shell", "arguments": "{}" }
                                  ]
                                }
                                """)
                        : mapper.readTree("""
                                {
                                  "id": "resp_2",
                                  "output": [
                                    { "type": "message", "content": [ { "type": "output_text", "text": "done" } ] }
                                  ]
                                }
                                """);
                })
        );

        service.start("run-timeline", "go");

        RunRecord record = store.load("run-timeline").orElseThrow();
        assertTrue(!record.events.isEmpty(), "a finished run keeps its trace");
        long previous = 0L;
        for (RunRecord.TraceEvent event : record.events) {
            assertTrue(event.ts() >= 1_000L, "event " + event.id() + " has no clock time");
            assertTrue(event.ts() >= previous, "event " + event.id() + " is stamped before the one above it");
            previous = event.ts();
        }
        assertEquals(1_000L, record.events.get(0).ts(), "the first step is stamped when the run starts");
    }

    private record StubResponseSpec(int statusCode, String body, Map<String, List<String>> headers) {}

    private static final class StubHttpClient extends HttpClient {
        private final Queue<StubResponseSpec> responses;
        private final AtomicInteger attempts;

        StubHttpClient(Queue<StubResponseSpec> responses, AtomicInteger attempts) {
            this.responses = responses;
            this.attempts = attempts;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
            attempts.incrementAndGet();
            StubResponseSpec spec = responses.remove();
            return (HttpResponse<T>) new StubHttpResponse(request, spec.statusCode(), spec.body(), spec.headers());
        }

        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { return null; }
        @Override public SSLParameters sslParameters() { return null; }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h) {
            throw new UnsupportedOperationException();
        }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h, HttpResponse.PushPromiseHandler<T> p) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class StubStreamResponse implements HttpResponse<InputStream> {
        private final HttpRequest request;
        private final int statusCode;
        private final byte[] body;

        StubStreamResponse(HttpRequest request, int statusCode, String body) {
            this.request = request;
            this.statusCode = statusCode;
            this.body = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }

        @Override public int statusCode() { return statusCode; }
        @Override public HttpRequest request() { return request; }
        @Override public Optional<HttpResponse<InputStream>> previousResponse() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (k, v) -> true); }
        @Override public InputStream body() { return new ByteArrayInputStream(body); }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return request.uri(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    private static final class StubHttpResponse implements HttpResponse<String> {
        private final HttpRequest request;
        private final int statusCode;
        private final String body;
        private final HttpHeaders headers;

        StubHttpResponse(HttpRequest request, int statusCode, String body, Map<String, List<String>> headerMap) {
            this.request = request;
            this.statusCode = statusCode;
            this.body = body;
            this.headers = HttpHeaders.of(headerMap, (k, v) -> true);
        }

        @Override public int statusCode() { return statusCode; }
        @Override public HttpRequest request() { return request; }
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return headers; }
        @Override public String body() { return body; }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return request.uri(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    /**
     * A store that keeps a copy of each record in a map. The copy is RunRecord.copy(), not a list of
     * fields written out again here: the hand-written version dropped every field it had not been
     * taught about, queueWaitMs among them, so a test could assert about a wait and be reading a zero
     * that never came from the queue.
     */
    private RunStore testStore(Map<String, RunRecord> backing) {
        return new RunStore() {
            @Override
            public void save(RunRecord record) {
                backing.put(record.runId, record.copy());
            }

            @Override
            public Optional<RunRecord> load(String runId) {
                RunRecord stored = backing.get(runId);
                return stored == null ? Optional.empty() : Optional.of(stored.copy());
            }
        };
    }

    @Test
    void pausedWorkerIsFencedAndDoesNotOverwriteActiveOwnersCompletedState() throws Exception {
        Map<String, RunRecord> backing = new ConcurrentHashMap<>();
        AtomicLong activeEpoch = new AtomicLong(0L);
        List<Runnable> leaseLostHooks = new CopyOnWriteArrayList<>();

        RunStore fencedStore = new RunStore() {
            @Override
            public RunLock acquireLock(String runId) {
                long token = activeEpoch.incrementAndGet();
                return new RunLock() {
                    @Override public long fencingToken() { return token; }
                    @Override public void onLeaseLost(Runnable listener) { leaseLostHooks.add(listener); }
                    @Override public void close() {}
                };
            }

            @Override
            public void save(RunRecord record) {
                backing.put(record.runId, record.copy());
            }

            @Override
            public long saveWithCursor(RunRecord record, long fencingToken) {
                if (fencingToken < activeEpoch.get()) {
                    throw new com.agent.app.runs.FencedRunException("fenced token " + fencingToken);
                }
                save(record);
                return 1L;
            }

            @Override
            public long appendEventWithCursor(String runId, RunRecord.TraceEvent event, long fencingToken) {
                if (fencingToken < activeEpoch.get()) {
                    throw new com.agent.app.runs.FencedRunException("fenced token " + fencingToken);
                }
                return 1L;
            }

            @Override
            public Optional<RunRecord> load(String runId) {
                RunRecord stored = backing.get(runId);
                return stored == null ? Optional.empty() : Optional.of(stored.copy());
            }
        };

        CountDownLatch workerAPausedInModel = new CountDownLatch(1);
        CountDownLatch resumeWorkerA = new CountDownLatch(1);
        LLMService service = new LLMService(
                new ToolRegistry(),
                fencedStore,
                new CannedModelProvider(body -> {
                    workerAPausedInModel.countDown();
                    try {
                        assertTrue(resumeWorkerA.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return mapper.readTree("""
                            { "id": "resp_stale", "output": [
                              { "type": "message", "content": [ { "type": "output_text", "text": "stale from A" } ] } ] }
                            """);
                })
        );

        CompletableFuture<RunResult> workerA = service.startAsync("run-fenced-1", "hi", "user-1");
        assertTrue(workerAPausedInModel.await(5, TimeUnit.SECONDS));

        // While worker A is paused, worker B takes over (epoch 2) and completes the run
        assertEquals(2L, fencedStore.acquireLock("run-fenced-1").fencingToken());
        RunRecord bFinished = new RunRecord("run-fenced-1", "hi");
        bFinished.userId = "user-1";
        bFinished.status = RunStatus.COMPLETED;
        bFinished.finalResponse = "done by B";
        fencedStore.saveWithCursor(bFinished, 2L);
        leaseLostHooks.forEach(Runnable::run);

        // Worker A unpauses: must abort with FencedRunException and leave B's COMPLETED state untouched
        resumeWorkerA.countDown();
        CompletionException thrown = assertThrows(CompletionException.class, workerA::join);
        assertTrue(thrown.getCause() instanceof com.agent.app.runs.FencedRunException,
                "expected FencedRunException, got " + thrown.getCause());
        RunRecord persisted = fencedStore.load("run-fenced-1").orElseThrow();
        assertEquals(RunStatus.COMPLETED, persisted.status);
        assertEquals("done by B", persisted.finalResponse);
    }

    @Test
    void cancelRunDelegatesViaRequestCancelAndBusWhenLeaseHeldRemotely() {
        Map<String, RunRecord> backing = new ConcurrentHashMap<>();
        RunRecord running = new RunRecord("run-remote", "hi");
        running.userId = "user-1";
        running.status = RunStatus.RUNNING;
        backing.put("run-remote", running);
        AtomicBoolean cancelRecorded = new AtomicBoolean(false);
        RunEventBus bus = new RunEventBus();
        AtomicBoolean busNotified = new AtomicBoolean(false);
        AutoCloseable sub = bus.subscribeCancel("run-remote", () -> busNotified.set(true));

        RunStore remoteHeldStore = new RunStore() {
            @Override public void save(RunRecord record) {}
            @Override public Optional<RunRecord> load(String runId) { return Optional.ofNullable(backing.get(runId)); }
            @Override public RunLock acquireLock(String runId) {
                throw new com.agent.app.runs.LeaseConflictException("held by remote");
            }
            @Override public void requestCancel(String runId, long nowMillis) { cancelRecorded.set(true); }
        };

        LLMService service = new LLMService(
                new ToolRegistry(),
                remoteHeldStore,
                bus,
                new WorkspaceManager(),
                LLMService.noopSandboxExecutor(),
                new InMemoryConversationStore(),
                new CannedModelProvider(body -> {
                    throw new IllegalStateException("no model call expected");
                })
        );

        RunRecord ack = service.cancelRun("run-remote", "user-1");
        assertEquals("run-remote", ack.runId);
        assertTrue(cancelRecorded.get());
        assertTrue(busNotified.get());
        try { sub.close(); } catch (Exception ignored) {}
    }
}

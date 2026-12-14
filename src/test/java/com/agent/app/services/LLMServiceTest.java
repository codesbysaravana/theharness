package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunRecord.ToolCallStatus;
import com.agent.app.runs.RunStatus;
import com.agent.app.runs.RunStore;
import com.agent.app.services.LLMService.RunResult;
import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LLMServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void reapsTheSandboxContainerWhenTheRunCompletes(@TempDir Path runsDir) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool(
                "shell",
                "Pretends to be the sandbox tool and registers its container id.",
                null,
                (ctx, args) -> {
                    ctx.onContainerId().accept("cid-1");
                    return "exit_code: 0";
                }
        ));

        List<String> reaped = new ArrayList<>();
        List<ObjectNode> requests = new ArrayList<>();
        LLMService service = new LLMService(
                null,
                "test-key",
                registry,
                new FileRunStore(runsDir),
                new RunEventBus(),
                reaped::add
        ) {
            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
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
            }
        };

        RunResult result = service.start("run-1", "list the workspace");

        assertEquals("done", result.response());
        assertEquals(List.of("cid-1"), reaped, "the container must be removed once the run is done");
    }

    @Test
    void generateAsyncRunsOnVirtualThread() {
        AtomicBoolean ranOnVirtualThread = new AtomicBoolean(false);
        LLMService service = new LLMService(null, "test-key") {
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
        LLMService service = new LLMService(null, "test-key") {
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
        LLMService service = new LLMService(null, "test-key", registry) {
            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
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
            }
        };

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

        LLMService service = new LLMService(null, "test-key", registry, store) {
            int calls = 0;

            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                calls++;
                if (calls == 1) {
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
            }
        };

        RunResult result = service.start("ping");

        assertEquals(ToolCallStatus.RUNNING, observedStatusDuringExecution.get());
        assertEquals("done", result.response());
        assertEquals(RunStatus.COMPLETED, persisted.get(result.runId()).status);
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
        LLMService service = new LLMService(null, "test-key", registry, store) {
            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                capturedRequests.add(body);
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "one and two" } ] }
                          ]
                        }
                        """);
            }
        };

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
        LLMService service = new LLMService(null, "test-key", new ToolRegistry(), store) {
            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) {
                openAiCalls.incrementAndGet();
                throw new AssertionError("Should not call OpenAI for completed run");
            }
        };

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

        LLMService service = new LLMService(null, "test-key", registry, store);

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

        LLMService service = new LLMService(null, "test-key", registry, store) {
            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "completed after retry" } ] }
                          ]
                        }
                        """);
            }
        };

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
        LLMService crashedService = new LLMService(null, "test-key", registry, storeBeforeRestart) {
            int calls = 0;

            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                calls++;
                if (calls == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "output": [
                                { "type": "function_call", "call_id": "call_1", "name": "add", "arguments": "{}" }
                              ]
                            }
                            """);
                }
                throw new RuntimeException("Simulated process crash before second OpenAI response");
            }
        };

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

        LLMService restartedService = new LLMService(null, "test-key", registry, storeAfterRestart) {
            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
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
            }
        };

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

        LLMService service = new LLMService(null, "test-key", registry, testStore(new HashMap<>())) {
            int calls = 0;

            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                calls++;
                if (calls == 1) {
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
            }
        };

        RunResult result = service.start("run-ctx-99", "check context");

        assertEquals("run-ctx-99", seenRunId.get());
        assertEquals("done", result.response());
    }

    @Test
    void persistsContainerIdAndPassesItToSubsequentStepsAndResume(@TempDir Path tempDir) throws Exception {
        List<String> seenContainerIds = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("sandbox_op", "Uses container", null, (ctx, args) -> {
            seenContainerIds.add(ctx.containerId());
            if (ctx.containerId() == null) {
                ctx.onContainerId().accept("cid-persisted");
            }
            return "ok";
        }));

        FileRunStore storeBeforeCrash = new FileRunStore(tempDir);
        LLMService crashingService = new LLMService(null, "test-key", registry, storeBeforeCrash) {
            int calls = 0;

            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                calls++;
                if (calls == 1) {
                    return mapper.readTree("""
                            {
                              "id": "resp_1",
                              "output": [
                                { "type": "function_call", "call_id": "call_1", "name": "sandbox_op", "arguments": "{}" }
                              ]
                            }
                            """);
                }
                throw new RuntimeException("Crash before step 2");
            }
        };

        assertThrows(RuntimeException.class, () -> crashingService.start("run-box", "create file"));
        assertEquals("cid-persisted", storeBeforeCrash.load("run-box").orElseThrow().containerId);

        FileRunStore storeAfterRestart = new FileRunStore(tempDir);
        LLMService resumedService = new LLMService(null, "test-key", registry, storeAfterRestart) {
            int calls = 0;

            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                calls++;
                if (calls == 1) {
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
            }
        };

        RunResult result = resumedService.resume("run-box");

        assertEquals("all set", result.response());
        assertEquals(java.util.Arrays.asList(null, "cid-persisted"), seenContainerIds);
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

        LLMService service = new LLMService(null, "test-key", registry, store) {
            @Override
            protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
                inFlight.countDown();
                assertTrue(allowFinish.await(5, TimeUnit.SECONDS));
                return mapper.readTree("""
                        {
                          "id": "resp_2",
                          "output": [
                            { "type": "message", "content": [ { "type": "output_text", "text": "finished once" } ] }
                          ]
                        }
                        """);
            }
        };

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

    private RunStore testStore(Map<String, RunRecord> backing) {
        return new RunStore() {
            @Override
            public void save(RunRecord record) {
                RunRecord copy = new RunRecord();
                copy.runId = record.runId;
                copy.userId = record.userId;
                copy.status = record.status;
                copy.step = record.step;
                copy.lastResponseId = record.lastResponseId;
                copy.containerId = record.containerId;
                copy.currentToolCalls = record.currentToolCalls == null
                        ? new ArrayList<>()
                        : new ArrayList<>(record.currentToolCalls);
                copy.events = record.events == null
                        ? new ArrayList<>()
                        : new ArrayList<>(record.events);
                copy.prompt = record.prompt;
                copy.finalResponse = record.finalResponse;
                copy.error = record.error;
                copy.startedAt = record.startedAt;
                copy.endedAt = record.endedAt;
                backing.put(record.runId, copy);
            }

            @Override
            public Optional<RunRecord> load(String runId) {
                RunRecord stored = backing.get(runId);
                if (stored == null) {
                    return Optional.empty();
                }
                RunRecord copy = new RunRecord();
                copy.runId = stored.runId;
                copy.userId = stored.userId;
                copy.status = stored.status;
                copy.step = stored.step;
                copy.lastResponseId = stored.lastResponseId;
                copy.containerId = stored.containerId;
                copy.currentToolCalls = new ArrayList<>(stored.currentToolCalls);
                copy.events = stored.events == null
                        ? new ArrayList<>()
                        : new ArrayList<>(stored.events);
                copy.prompt = stored.prompt;
                copy.finalResponse = stored.finalResponse;
                copy.error = stored.error;
                copy.startedAt = stored.startedAt;
                copy.endedAt = stored.endedAt;
                return Optional.of(copy);
            }
        };
    }
}

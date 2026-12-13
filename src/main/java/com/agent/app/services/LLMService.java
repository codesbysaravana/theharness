package com.agent.app.services;

import com.agent.app.config.Config;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunRecord.ToolCall;
import com.agent.app.runs.RunRecord.ToolCallStatus;
import com.agent.app.runs.RunStatus;
import com.agent.app.runs.RunStore;
import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;

public class LLMService {

    public record RunResult(String runId, String response) {}

    private static final URI RESPONSES_URI = URI.create("https://api.openai.com/v1/responses");
    private static final Executor VIRTUAL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final int MAX_TOOL_STEPS = 5;

    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final String apiKey;
    private final ToolRegistry toolRegistry;
    private final RunStore runStore;

    public LLMService() {
        this(new ToolRegistry());
    }

    public LLMService(ToolRegistry toolRegistry) {
        this(toolRegistry, inMemoryRunStore());
    }

    public LLMService(ToolRegistry toolRegistry, RunStore runStore) {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build(),
                Config.getOpenAiApiKey(),
                toolRegistry,
                runStore);
    }

    LLMService(HttpClient httpClient, String apiKey) {
        this(httpClient, apiKey, new ToolRegistry(), inMemoryRunStore());
    }

    LLMService(HttpClient httpClient, String apiKey, ToolRegistry toolRegistry) {
        this(httpClient, apiKey, toolRegistry, inMemoryRunStore());
    }

    protected LLMService(HttpClient httpClient, String apiKey, ToolRegistry toolRegistry, RunStore runStore) {
        this.httpClient = httpClient;
        this.mapper = new ObjectMapper();
        this.apiKey = apiKey;
        this.toolRegistry = toolRegistry;
        this.runStore = runStore;
    }

    public CompletableFuture<String> generateAsync(String prompt) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return generate(prompt);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, VIRTUAL_EXECUTOR);
    }

    public CompletableFuture<RunResult> startAsync(String prompt) {
        return startAsync(UUID.randomUUID().toString(), prompt);
    }

    public CompletableFuture<RunResult> startAsync(String runId, String prompt) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return start(runId, prompt, null);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, VIRTUAL_EXECUTOR);
    }

    public CompletableFuture<RunResult> startAsync(String runId, String prompt, String userId) {
        if (userId == null) {
            return startAsync(runId, prompt);
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                return start(runId, prompt, userId);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, VIRTUAL_EXECUTOR);
    }

    public CompletableFuture<RunResult> resumeAsync(String runId) {
        return resumeAsync(runId, false);
    }

    public CompletableFuture<RunResult> resumeAsync(String runId, boolean retryRunning) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return resume(runId, retryRunning);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, VIRTUAL_EXECUTOR);
    }

    public CompletableFuture<List<RunRecord>> listRunsAsync() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return listRuns();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, VIRTUAL_EXECUTOR);
    }

    public List<RunRecord> listRuns() {
        return runStore.listAll();
    }

    public String generate(String prompt) throws Exception {
        return start(prompt).response();
    }

    public RunResult start(String prompt) throws Exception {
        return start(UUID.randomUUID().toString(), prompt);
    }

    public RunResult start(String runId, String prompt) throws Exception {
        return start(runId, prompt, null);
    }

    public RunResult start(String runId, String prompt, String userId) throws Exception {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }

        try (RunStore.RunLock ignored = runStore.acquireLock(runId)) {
            RunRecord record = new RunRecord(runId, prompt);
            record.userId = userId;
            runStore.save(record);
            return continueRun(record, false);
        }
    }

    public RunResult resume(String runId) throws Exception {
        return resume(runId, false);
    }

    public RunResult resume(String runId, boolean retryRunning) throws Exception {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }

        try (RunStore.RunLock ignored = runStore.acquireLock(runId)) {
            RunRecord record = runStore.load(runId)
                    .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));

            if (record.status == RunStatus.COMPLETED) {
                return new RunResult(record.runId, record.finalResponse);
            }

            return continueRun(record, retryRunning);
        }
    }

    private RunResult continueRun(RunRecord record, boolean retryRunning) throws Exception {
        try {
            while (record.step < MAX_TOOL_STEPS) {
                ArrayNode pendingOutputs = null;
                if (record.currentToolCalls != null && !record.currentToolCalls.isEmpty()) {
                    pendingOutputs = executeAndCheckpointToolCalls(record, retryRunning);
                }

                ObjectNode body = mapper.createObjectNode();
                body.put("model", "gpt-5-nano");
                if (!toolRegistry.isEmpty()) {
                    body.set("tools", toolRegistry.toToolsJson(mapper));
                }
                if (record.lastResponseId == null) {
                    body.put("input", record.prompt);
                } else {
                    body.put("previous_response_id", record.lastResponseId);
                    body.set("input", pendingOutputs);
                }

                JsonNode root = sendResponsesRequest(body);
                List<ToolCall> nextCalls = extractToolCalls(root);

                if (nextCalls.isEmpty()) {
                    record.finalResponse = extractOutputText(root);
                    record.currentToolCalls = new ArrayList<>();
                    record.status = RunStatus.COMPLETED;
                    runStore.save(record);
                    return new RunResult(record.runId, record.finalResponse);
                }

                record.lastResponseId = root.path("id").asText();
                record.currentToolCalls = nextCalls;
                record.step++;
                record.status = RunStatus.RUNNING;
                runStore.save(record);
            }

            throw new RuntimeException("Exceeded max tool call steps (" + MAX_TOOL_STEPS + ")");
        } catch (Exception e) {
            record.status = RunStatus.FAILED;
            runStore.save(record);
            throw e;
        }
    }

    protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(RESPONSES_URI)
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new RuntimeException(
                    "OpenAI API error (" + response.statusCode() + "): " + response.body()
            );
        }

        return mapper.readTree(response.body());
    }

    private List<ToolCall> extractToolCalls(JsonNode root) {
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode item : root.path("output")) {
            if (!"function_call".equals(item.path("type").asText())) {
                continue;
            }
            calls.add(new ToolCall(
                    item.path("call_id").asText(),
                    item.path("name").asText(),
                    item.path("arguments").asText("{}"),
                    ToolCallStatus.PENDING,
                    null
            ));
        }
        return calls;
    }

    private ArrayNode executeAndCheckpointToolCalls(RunRecord record, boolean retryRunning) {
        ArrayNode outputs = mapper.createArrayNode();
        for (int i = 0; i < record.currentToolCalls.size(); i++) {
            ToolCall call = record.currentToolCalls.get(i);
            String result;

            if (call.status() == ToolCallStatus.COMPLETED || call.status() == ToolCallStatus.FAILED) {
                result = call.output();
            } else {
                if (call.status() == ToolCallStatus.RUNNING && !retryRunning) {
                    throw new IllegalStateException(
                            "Tool call '" + call.name() + "' (" + call.callId()
                                    + ") was interrupted while RUNNING; resume with retryRunning=true to re-execute"
                    );
                }

                ToolCall running = new ToolCall(
                        call.callId(),
                        call.name(),
                        call.arguments(),
                        ToolCallStatus.RUNNING,
                        call.output()
                );
                record.currentToolCalls.set(i, running);
                runStore.save(record);

                result = runTool(record, call.name(), call.arguments());

                ToolCall completed = new ToolCall(
                        call.callId(),
                        call.name(),
                        call.arguments(),
                        ToolCallStatus.COMPLETED,
                        result
                );
                record.currentToolCalls.set(i, completed);
                runStore.save(record);
            }

            ObjectNode outputItem = mapper.createObjectNode();
            outputItem.put("type", "function_call_output");
            outputItem.put("call_id", call.callId());
            outputItem.put("output", result);
            outputs.add(outputItem);
        }
        return outputs;
    }

    private String runTool(RunRecord record, String name, String rawArgs) {
        Tool tool = toolRegistry.get(name);
        if (tool == null) {
            return "Unknown tool: " + name;
        }
        try {
            JsonNode args = (rawArgs == null || rawArgs.isBlank())
                    ? mapper.createObjectNode()
                    : mapper.readTree(rawArgs);
            Tool.Context context = new Tool.Context(
                    record.runId,
                    record.containerId,
                    newContainerId -> {
                        record.containerId = newContainerId;
                        runStore.save(record);
                    }
            );
            return tool.handler().apply(context, args);
        } catch (Exception e) {
            return "Tool error: " + e.getMessage();
        }
    }

    private String extractOutputText(JsonNode root) {
        for (JsonNode item : root.path("output")) {
            if ("message".equals(item.path("type").asText())) {
                for (JsonNode content : item.path("content")) {
                    if ("output_text".equals(content.path("type").asText())) {
                        return content.path("text").asText();
                    }
                }
            }
        }
        throw new RuntimeException("No text returned by OpenAI");
    }

    private static RunStore inMemoryRunStore() {
        final class LockEntry {
            final ReentrantLock reentrantLock = new ReentrantLock();
            int refs = 0;
        }

        Map<String, RunRecord> store = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, LockEntry> locks = new ConcurrentHashMap<>();
        return new RunStore() {
            @Override
            public void save(RunRecord record) {
                LockEntry entry = pin(record.runId);
                entry.reentrantLock.lock();
                try {
                    store.put(record.runId, copyOf(record));
                } finally {
                    entry.reentrantLock.unlock();
                    unpin(record.runId, entry);
                }
            }

            @Override
            public Optional<RunRecord> load(String runId) {
                LockEntry entry = pin(runId);
                entry.reentrantLock.lock();
                try {
                    RunRecord stored = store.get(runId);
                    return stored == null ? Optional.empty() : Optional.of(copyOf(stored));
                } finally {
                    entry.reentrantLock.unlock();
                    unpin(runId, entry);
                }
            }

            @Override
            public List<RunRecord> listAll() {
                List<RunRecord> all = new ArrayList<>(store.size());
                for (RunRecord stored : store.values()) {
                    all.add(copyOf(stored));
                }
                return all;
            }

            @Override
            public RunLock acquireLock(String runId) {
                LockEntry entry = pin(runId);
                if (entry.reentrantLock.isHeldByCurrentThread() || !entry.reentrantLock.tryLock()) {
                    unpin(runId, entry);
                    throw new IllegalStateException("Run is already locked: " + runId);
                }
                return () -> {
                    entry.reentrantLock.unlock();
                    unpin(runId, entry);
                };
            }

            private LockEntry pin(String runId) {
                return locks.compute(runId, (k, existing) -> {
                    LockEntry entry = existing != null ? existing : new LockEntry();
                    entry.refs++;
                    return entry;
                });
            }

            private void unpin(String runId, LockEntry entry) {
                locks.computeIfPresent(runId, (k, existing) -> {
                    if (existing != entry) {
                        return existing;
                    }
                    existing.refs--;
                    return existing.refs == 0 ? null : existing;
                });
            }

            private RunRecord copyOf(RunRecord source) {
                RunRecord copy = new RunRecord();
                copy.runId = source.runId;
                copy.userId = source.userId;
                copy.status = source.status;
                copy.step = source.step;
                copy.lastResponseId = source.lastResponseId;
                copy.containerId = source.containerId;
                copy.currentToolCalls = source.currentToolCalls == null
                        ? new ArrayList<>()
                        : new ArrayList<>(source.currentToolCalls);
                copy.prompt = source.prompt;
                copy.finalResponse = source.finalResponse;
                return copy;
            }
        };
    }
}

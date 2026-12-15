package com.agent.app.services;

import com.agent.app.config.Config;
import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunRecord.ToolCall;
import com.agent.app.runs.RunRecord.ToolCallStatus;
import com.agent.app.runs.RunRecord.TraceEvent;
import com.agent.app.runs.RunStatus;
import com.agent.app.runs.RunStore;
import com.agent.app.tools.SandboxExecutor;
import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;

public class LLMService {

    public record RunResult(String runId, String response) {}

    public static final class RunCapacityException extends RuntimeException {
        private final int retryAfterSeconds;

        public RunCapacityException(int retryAfterSeconds, String message) {
            super(message);
            this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
        }

        public int retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    @FunctionalInterface
    interface BackoffSleeper {
        void sleep(long millis) throws InterruptedException;
    }

    public static final int DEFAULT_RETRY_AFTER_SECONDS = 5;
    private static final URI RESPONSES_URI = URI.create("https://api.openai.com/v1/responses");
    private static final Executor VIRTUAL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final int MAX_HTTP_RETRIES = 3;
    private static final long INITIAL_BACKOFF_MS = 500L;
    private static final long MAX_RETRY_AFTER_MS = 10_000L;
    private static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(429, 500, 502, 503);

    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final String apiKey;
    private final ToolRegistry toolRegistry;
    private final RunStore runStore;
    private final RunEventBus eventBus;
    private final WorkspaceManager workspaceManager;
    private final SandboxExecutor sandboxExecutor;
    private final int maxToolSteps;
    private final Semaphore runSemaphore;
    private final BackoffSleeper sleeper;
    private final DoubleSupplier jitterSource;

    public LLMService() {
        this(new ToolRegistry());
    }

    public LLMService(ToolRegistry toolRegistry) {
        this(toolRegistry, inMemoryRunStore());
    }

    public LLMService(ToolRegistry toolRegistry, RunStore runStore) {
        this(toolRegistry, runStore, new WorkspaceManager(), noopSandboxExecutor());
    }

    public LLMService(
            ToolRegistry toolRegistry,
            RunStore runStore,
            WorkspaceManager workspaceManager,
            SandboxExecutor sandboxExecutor
    ) {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build(),
                Config.getOpenAiApiKey(),
                toolRegistry,
                runStore,
                new RunEventBus(),
                workspaceManager,
                sandboxExecutor,
                Config.getMaxConcurrentRuns(),
                Config.getMaxToolSteps(),
                Thread::sleep,
                () -> ThreadLocalRandom.current().nextDouble());
    }

    LLMService(HttpClient httpClient, String apiKey) {
        this(httpClient, apiKey, new ToolRegistry(), inMemoryRunStore(), new RunEventBus());
    }

    LLMService(HttpClient httpClient, String apiKey, ToolRegistry toolRegistry) {
        this(httpClient, apiKey, toolRegistry, inMemoryRunStore(), new RunEventBus());
    }

    protected LLMService(HttpClient httpClient, String apiKey, ToolRegistry toolRegistry, RunStore runStore) {
        this(httpClient, apiKey, toolRegistry, runStore, new RunEventBus());
    }

    protected LLMService(
            HttpClient httpClient,
            String apiKey,
            ToolRegistry toolRegistry,
            RunStore runStore,
            RunEventBus eventBus
    ) {
        this(httpClient, apiKey, toolRegistry, runStore, eventBus, new WorkspaceManager(), noopSandboxExecutor());
    }

    protected LLMService(
            HttpClient httpClient,
            String apiKey,
            ToolRegistry toolRegistry,
            RunStore runStore,
            RunEventBus eventBus,
            WorkspaceManager workspaceManager,
            SandboxExecutor sandboxExecutor
    ) {
        this(
                httpClient,
                apiKey,
                toolRegistry,
                runStore,
                eventBus,
                workspaceManager,
                sandboxExecutor,
                Config.getMaxConcurrentRuns(),
                Config.getMaxToolSteps(),
                Thread::sleep,
                () -> ThreadLocalRandom.current().nextDouble()
        );
    }

    LLMService(
            HttpClient httpClient,
            String apiKey,
            ToolRegistry toolRegistry,
            RunStore runStore,
            int maxConcurrentRuns
    ) {
        this(
                httpClient,
                apiKey,
                toolRegistry,
                runStore,
                new RunEventBus(),
                new WorkspaceManager(),
                noopSandboxExecutor(),
                maxConcurrentRuns,
                Config.getMaxToolSteps(),
                Thread::sleep,
                () -> ThreadLocalRandom.current().nextDouble()
        );
    }

    LLMService(
            HttpClient httpClient,
            String apiKey,
            ToolRegistry toolRegistry,
            RunStore runStore,
            RunEventBus eventBus,
            WorkspaceManager workspaceManager,
            SandboxExecutor sandboxExecutor,
            int maxConcurrentRuns,
            int maxToolSteps,
            BackoffSleeper sleeper,
            DoubleSupplier jitterSource
    ) {
        if (maxConcurrentRuns < 1) {
            throw new IllegalArgumentException("maxConcurrentRuns must be at least 1");
        }
        if (maxToolSteps < 1) {
            throw new IllegalArgumentException("maxToolSteps must be at least 1");
        }
        this.httpClient = httpClient;
        this.mapper = new ObjectMapper();
        this.apiKey = apiKey;
        this.toolRegistry = toolRegistry;
        this.runStore = runStore;
        this.eventBus = eventBus;
        this.workspaceManager = workspaceManager != null ? workspaceManager : new WorkspaceManager();
        this.sandboxExecutor = sandboxExecutor != null ? sandboxExecutor : noopSandboxExecutor();
        this.maxToolSteps = maxToolSteps;
        this.runSemaphore = new Semaphore(maxConcurrentRuns);
        this.sleeper = sleeper != null ? sleeper : Thread::sleep;
        this.jitterSource = jitterSource != null ? jitterSource : () -> ThreadLocalRandom.current().nextDouble();
    }

    public AutoCloseable subscribeRun(String runId, Consumer<RunRecord> listener) {
        return eventBus.subscribe(runId, listener);
    }

    public int subscriberCount(String runId) {
        return eventBus.subscriberCount(runId);
    }

    public boolean runExists(String runId) {
        return runId != null && !runId.isBlank() && runStore.load(runId).isPresent();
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
        return supplyWithPermit(() -> runStart(runId, prompt, null));
    }

    public CompletableFuture<RunResult> startAsync(String runId, String prompt, String userId) {
        if (userId == null) {
            return startAsync(runId, prompt);
        }
        return supplyWithPermit(() -> runStart(runId, prompt, userId));
    }

    public CompletableFuture<RunResult> resumeAsync(String runId) {
        return resumeAsync(runId, false);
    }

    public CompletableFuture<RunResult> resumeAsync(String runId, boolean retryRunning) {
        return supplyWithPermit(() -> runResume(runId, retryRunning, null));
    }

    public CompletableFuture<RunResult> resumeAsync(String runId, boolean retryRunning, String userId) {
        if (userId == null) {
            return resumeAsync(runId, retryRunning);
        }
        return supplyWithPermit(() -> runResume(runId, retryRunning, userId));
    }

    @FunctionalInterface
    private interface CheckedRunSupplier {
        RunResult get() throws Exception;
    }

    private CompletableFuture<RunResult> supplyWithPermit(CheckedRunSupplier action) {
        try {
            acquireRunPermit();
        } catch (RunCapacityException e) {
            return CompletableFuture.failedFuture(e);
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return action.get();
                } catch (Exception e) {
                    throw new CompletionException(e);
                } finally {
                    runSemaphore.release();
                }
            }, VIRTUAL_EXECUTOR);
        } catch (RuntimeException | Error e) {
            runSemaphore.release();
            return CompletableFuture.failedFuture(e);
        }
    }

    public CompletableFuture<List<RunRecord>> listRunsAsync() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return listRuns(null);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, VIRTUAL_EXECUTOR);
    }

    public CompletableFuture<List<RunRecord>> listRunsAsync(String userId) {
        if (userId == null) {
            return listRunsAsync();
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                return listRuns(userId);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, VIRTUAL_EXECUTOR);
    }

    public CompletableFuture<RunRecord> getRunAsync(String runId, String userId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return getRun(runId, userId);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, VIRTUAL_EXECUTOR);
    }

    public List<RunRecord> listRuns() {
        return listRuns(null);
    }

    public List<RunRecord> listRuns(String userId) {
        List<RunRecord> all = runStore.listAll();
        if (userId == null) {
            return all;
        }
        List<RunRecord> owned = new ArrayList<>();
        for (RunRecord record : all) {
            if (userId.equals(record.userId)) {
                owned.add(record);
            }
        }
        return owned;
    }

    public RunRecord getRun(String runId, String userId) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }
        RunRecord record = runStore.load(runId)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
        if (userId != null && !userId.equals(record.userId)) {
            throw new SecurityException("Forbidden: run belongs to another user");
        }
        return record;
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
        acquireRunPermit();
        try {
            return runStart(runId, prompt, userId);
        } finally {
            runSemaphore.release();
        }
    }

    private RunResult runStart(String runId, String prompt, String userId) throws Exception {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }

        try (RunStore.RunLock ignored = runStore.acquireLock(runId)) {
            RunRecord record = new RunRecord(runId, prompt);
            record.userId = userId;
            saveAndPublish(record);
            return continueRun(record, false);
        }
    }

    public RunResult resume(String runId) throws Exception {
        return resume(runId, false);
    }

    public RunResult resume(String runId, boolean retryRunning) throws Exception {
        return resume(runId, retryRunning, null);
    }

    public RunResult resume(String runId, boolean retryRunning, String userId) throws Exception {
        acquireRunPermit();
        try {
            return runResume(runId, retryRunning, userId);
        } finally {
            runSemaphore.release();
        }
    }

    private RunResult runResume(String runId, boolean retryRunning, String userId) throws Exception {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }

        try (RunStore.RunLock ignored = runStore.acquireLock(runId)) {
            RunRecord record = runStore.load(runId)
                    .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));

            if (userId != null && !userId.equals(record.userId)) {
                throw new SecurityException("Forbidden: run belongs to another user");
            }

            if (record.status == RunStatus.COMPLETED) {
                return new RunResult(record.runId, record.finalResponse);
            }

            return continueRun(record, retryRunning);
        }
    }

    private void acquireRunPermit() {
        if (!runSemaphore.tryAcquire()) {
            throw new RunCapacityException(
                    DEFAULT_RETRY_AFTER_SECONDS,
                    "Too many concurrent runs in progress; retry shortly"
            );
        }
    }

    private RunResult continueRun(RunRecord record, boolean retryRunning) throws Exception {
        if (record.events == null) {
            record.events = new ArrayList<>();
        }
        record.error = null;
        record.endedAt = null;
        if (record.startedAt == 0L) {
            record.startedAt = System.currentTimeMillis();
        }
        try {
            while (record.step < maxToolSteps) {
                ArrayNode pendingOutputs = null;
                if (record.currentToolCalls != null && !record.currentToolCalls.isEmpty()) {
                    pendingOutputs = executeAndCheckpointToolCalls(record, retryRunning);
                }

                int stepNumber = record.step + 1;
                record.events.add(new TraceEvent(
                        "ev-step-" + stepNumber + "-" + System.nanoTime(),
                        "step",
                        0,
                        "step " + stepNumber,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null
                ));
                saveAndPublish(record);

                ObjectNode body = mapper.createObjectNode();
                body.put("model", "gpt-4o-mini");
                if (!toolRegistry.isEmpty()) {
                    body.set("tools", toolRegistry.toToolsJson(mapper));
                }
                String reqMeta = "gpt-4o-mini";
                if (record.lastResponseId == null) {
                    body.put("input", record.prompt);
                } else {
                    body.put("previous_response_id", record.lastResponseId);
                    body.set("input", pendingOutputs);
                    reqMeta = "previous_response_id " + record.lastResponseId;
                }

                long reqStart = System.currentTimeMillis();
                JsonNode root = sendResponsesRequest(body);
                long reqLatencyMs = Math.max(0L, System.currentTimeMillis() - reqStart);

                JsonNode usage = root.path("usage");
                Integer tokensIn = usage.has("input_tokens") ? usage.path("input_tokens").asInt() : null;
                Integer tokensOut = usage.has("output_tokens") ? usage.path("output_tokens").asInt() : null;
                record.events.add(new TraceEvent(
                        "ev-req-" + stepNumber + "-" + System.nanoTime(),
                        "request",
                        1,
                        "POST /v1/responses",
                        reqMeta,
                        null,
                        reqLatencyMs,
                        tokensIn,
                        tokensOut,
                        null,
                        null,
                        null
                ));

                List<ToolCall> nextCalls = extractToolCalls(root);

                if (nextCalls.isEmpty()) {
                    record.finalResponse = extractOutputText(root);
                    record.currentToolCalls = new ArrayList<>();
                    record.events.add(new TraceEvent(
                            "ev-msg-" + stepNumber + "-" + System.nanoTime(),
                            "message",
                            2,
                            "output_text",
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null
                    ));
                    record.status = RunStatus.COMPLETED;
                    record.endedAt = System.currentTimeMillis();
                    releaseSandbox(record);
                    saveAndPublish(record);
                    return new RunResult(record.runId, record.finalResponse);
                }

                record.lastResponseId = root.path("id").asText();
                record.currentToolCalls = nextCalls;
                for (ToolCall tc : nextCalls) {
                    upsertToolTraceEvent(record, tc, null);
                }
                record.step++;
                record.status = RunStatus.RUNNING;
                saveAndPublish(record);
            }

            throw new RuntimeException("Exceeded max tool call steps (" + maxToolSteps + ")");
        } catch (Exception e) {
            record.status = RunStatus.FAILED;
            record.error = e.getMessage();
            record.endedAt = System.currentTimeMillis();
            releaseSandbox(record);
            record.events.add(new TraceEvent(
                    "ev-err-" + System.nanoTime(),
                    "error",
                    0,
                    "run failed",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    e.getMessage()
            ));
            saveAndPublish(record);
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

        for (int attempt = 0; ; attempt++) {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();

            if (status >= 200 && status < 300) {
                return mapper.readTree(response.body());
            }

            if (!RETRYABLE_STATUS_CODES.contains(status) || attempt >= MAX_HTTP_RETRIES) {
                throw new RuntimeException(
                        "OpenAI API error (" + status + "): " + response.body()
                );
            }

            long delayMs = computeBackoffMs(attempt, response);
            try {
                sleeper.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
        }
    }

    private long computeBackoffMs(int attempt, HttpResponse<String> response) {
        long windowMs = INITIAL_BACKOFF_MS << attempt;
        long halfWindowMs = windowMs / 2;
        double sample = Math.max(0.0, Math.min(1.0, jitterSource.getAsDouble()));
        long jitteredMs = halfWindowMs + Math.round(sample * (windowMs - halfWindowMs));

        if (response.statusCode() == 429) {
            long retryAfterMs = parseRetryAfterMs(response.headers().firstValue("Retry-After").orElse(null));
            if (retryAfterMs > jitteredMs) {
                return Math.min(retryAfterMs, MAX_RETRY_AFTER_MS);
            }
        }
        return jitteredMs;
    }

    private static long parseRetryAfterMs(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return 0L;
        }
        try {
            long seconds = Long.parseLong(headerValue.trim());
            return seconds > 0 ? seconds * 1000L : 0L;
        } catch (NumberFormatException ignored) {
            return 0L;
        }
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
                upsertToolTraceEvent(record, running, null);
                saveAndPublish(record);

                long toolStart = System.currentTimeMillis();
                result = runTool(record, call.name(), call.arguments());
                long toolLatencyMs = Math.max(0L, System.currentTimeMillis() - toolStart);

                ToolCall completed = new ToolCall(
                        call.callId(),
                        call.name(),
                        call.arguments(),
                        ToolCallStatus.COMPLETED,
                        result
                );
                record.currentToolCalls.set(i, completed);
                upsertToolTraceEvent(record, completed, toolLatencyMs);
                saveAndPublish(record);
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
            Path workspace = workspaceManager.workspaceFor(record.runId);
            Tool.Context context = new Tool.Context(record.runId, workspace);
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

    /**
     * Releases any cached ephemeral sandbox executor once the run reaches a terminal state.
     * The durable workspace directory on the host volume stays intact for future resume.
     */
    private void releaseSandbox(RunRecord record) {
        try {
            sandboxExecutor.release(record.runId);
        } catch (RuntimeException e) {
            System.err.println("Could not release sandbox for run " + record.runId + ": " + e.getMessage());
        }
    }

    private static SandboxExecutor noopSandboxExecutor() {
        return new SandboxExecutor() {
            @Override
            public ExecutionResult execute(String runId, Path workspace, String command, Duration timeout) {
                return new ExecutionResult(0, "", false);
            }

            @Override
            public void release(String runId) {}

            @Override
            public int sweepOrphans(Set<String> liveRunIds) {
                return 0;
            }
        };
    }

    private void saveAndPublish(RunRecord record) {
        record.lastHeartbeatAt = System.currentTimeMillis();
        runStore.save(record);
        eventBus.publish(snapshotOf(record));
    }

    private void upsertToolTraceEvent(RunRecord record, ToolCall call, Long latencyMs) {
        if (record.events == null) {
            record.events = new ArrayList<>();
        }
        String eventId = "ev-tool-" + call.callId();
        TraceEvent updated = new TraceEvent(
                eventId,
                "tool",
                2,
                call.name(),
                call.arguments(),
                List.of(
                        List.of("call_id", call.callId() != null ? call.callId() : ""),
                        List.of("arguments", call.arguments() != null ? call.arguments() : "{}"),
                        List.of("output", call.output() != null ? call.output() : "— not returned —")
                ),
                latencyMs,
                null,
                null,
                null,
                call.status(),
                null
        );
        for (int idx = 0; idx < record.events.size(); idx++) {
            if (eventId.equals(record.events.get(idx).id())) {
                record.events.set(idx, updated);
                return;
            }
        }
        record.events.add(updated);
    }

    private static RunRecord snapshotOf(RunRecord source) {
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
        copy.events = source.events == null
                ? new ArrayList<>()
                : new ArrayList<>(source.events);
        copy.prompt = source.prompt;
        copy.finalResponse = source.finalResponse;
        copy.error = source.error;
        copy.startedAt = source.startedAt;
        copy.lastHeartbeatAt = source.lastHeartbeatAt;
        copy.endedAt = source.endedAt;
        return copy;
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
                return snapshotOf(source);
            }
        };
    }
}

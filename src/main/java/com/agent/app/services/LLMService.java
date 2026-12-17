package com.agent.app.services;

import com.agent.app.config.Config;
import com.agent.app.conversations.ConversationCompactor;
import com.agent.app.conversations.ConversationRecord;
import com.agent.app.conversations.ConversationService;
import com.agent.app.conversations.ConversationStore;
import com.agent.app.conversations.InMemoryConversationStore;
import com.agent.app.conversations.Turn;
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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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

    /** How a failed tool call is handed back to the model, so it cannot read the result as success. */
    static final String FAILED_TOOL_OUTPUT_PREFIX = "TOOL FAILED\n";
    private static final URI RESPONSES_URI = URI.create("https://api.openai.com/v1/responses");

    /**
     * The only standing guidance the model gets. Without it a run has no rule that says a fact has to
     * come from a tool, so a question about a repository it never read gets answered from memory in the
     * shape of a confident summary. Top-level instructions are not carried across
     * {@code previous_response_id}, so every request in a run sends them again.
     */
    static final String INSTRUCTIONS = """
            You are a coding agent working inside one sandboxed Linux container with a persistent /workspace.
            You act only through the tools you are given.

            Ground every claim in a tool result from this run. Anything you say about a repository, a website,
            a file, a command's output or an API has to come from a tool result in this run. You cannot see the
            user's machine, the internet or any repository unless a tool showed it to you.

            When a tool fails, exits non-zero, comes back empty, or you cannot reach what the user asked about,
            say exactly what failed and what you could not check, then stop. Never fill that gap with what is
            typical, likely or usually the case, and never present a guess as a fact about the code.

            If the sandbox cannot reach the network, use fetch_url to read a public page and git_clone to bring
            a public repository into /workspace; both run on the harness host. Then read it with read_file or
            run_command.

            Prefer read_file, write_file and edit_file over shell commands when reading or editing files.
            Use list_files to find out what a repository holds before reading its files one at a time.
            Use search_text to find where something is defined or used instead of reading every file.
            Use git_commit to commit work in the workspace repository. It never pushes, so never tell the user a commit is on GitHub.
            Use get_diff to see what a run changed, and report that diff instead of describing what you meant to change.
            """;
    private static final Executor VIRTUAL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final int MAX_HTTP_RETRIES = 3;
    private static final long INITIAL_BACKOFF_MS = 500L;
    private static final long MAX_RETRY_AFTER_MS = 10_000L;
    private static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(429, 500, 502, 503);

    /** What the stub provider says, so nobody mistakes a stubbed run for a real one in a trace. */
    static final String STUB_RESPONSE_TEXT = "stub model response";

    /** The stub provider's fixed cost per call: one wait, one input count, one output count. */
    record StubModelSettings(long delayMs, int inputTokens, int outputTokens) {
        StubModelSettings {
            if (delayMs < 0L) {
                throw new IllegalArgumentException("delayMs must not be negative");
            }
            if (inputTokens < 1 || outputTokens < 1) {
                throw new IllegalArgumentException("token counts must be at least 1");
            }
        }
    }

    private static final class ActiveRun {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicReference<Runnable> cancelHook = new AtomicReference<>();

        void cancel() {
            cancelled.set(true);
            Runnable hook = cancelHook.getAndSet(null);
            if (hook != null) {
                try {
                    hook.run();
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final String apiKey;
    private final ToolRegistry toolRegistry;
    private final RunStore runStore;
    private final RunEventBus eventBus;
    private final WorkspaceManager workspaceManager;
    private final ConversationService conversations;
    private final ConversationCompactor compactor;
    private final SandboxExecutor sandboxExecutor;
    private final int maxToolSteps;
    private final Duration runWallClock;
    private final Clock clock;
    private final Semaphore runSemaphore;
    private final int maxConcurrentRuns;
    /** Runs allowed to wait for a slot, and how long. Set from Config; a test can change them. */
    private volatile int maxQueuedRuns = Config.getMaxQueuedRuns();
    private volatile Duration queueWait = Config.getRunQueueWait();
    private final AtomicInteger queuedRuns = new AtomicInteger();
    private final StubModelSettings stubModel;
    private final AtomicLong stubCalls = new AtomicLong();
    private final BackoffSleeper sleeper;
    private final DoubleSupplier jitterSource;
    private final ConcurrentHashMap<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();
    private final ThreadLocal<Long> activeDeadlineMs = new ThreadLocal<>();
    /** Where this thread's model call sends output as it streams: (kind, text). Null means do not stream. */
    private final ThreadLocal<java.util.function.BiConsumer<String, String>> activeDeltaSink = new ThreadLocal<>();
    private volatile boolean streamModelOutput = false;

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
        this(toolRegistry, runStore, workspaceManager, sandboxExecutor, new InMemoryConversationStore());
    }

    public LLMService(
            ToolRegistry toolRegistry,
            RunStore runStore,
            WorkspaceManager workspaceManager,
            SandboxExecutor sandboxExecutor,
            ConversationStore conversationStore
    ) {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build(),
                Config.isStubModelProvider() ? null : Config.getOpenAiApiKey(),
                toolRegistry,
                runStore,
                new RunEventBus(),
                workspaceManager,
                sandboxExecutor,
                Config.getMaxConcurrentRuns(),
                Config.getMaxToolSteps(),
                Config.getRunWallClock(),
                Clock.systemUTC(),
                Thread::sleep,
                () -> ThreadLocalRandom.current().nextDouble(),
                conversationStore,
                Config.isStubModelProvider() ? stubSettingsFromConfig() : null);
    }

    private static StubModelSettings stubSettingsFromConfig() {
        return new StubModelSettings(
                Config.getStubModelDelayMs(),
                Config.getStubModelInputTokens(),
                Config.getStubModelOutputTokens()
        );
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
                new InMemoryConversationStore()
        );
    }

    protected LLMService(
            HttpClient httpClient,
            String apiKey,
            ToolRegistry toolRegistry,
            RunStore runStore,
            RunEventBus eventBus,
            WorkspaceManager workspaceManager,
            SandboxExecutor sandboxExecutor,
            ConversationStore conversationStore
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
                Config.getRunWallClock(),
                Clock.systemUTC(),
                Thread::sleep,
                () -> ThreadLocalRandom.current().nextDouble(),
                conversationStore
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
                Config.getRunWallClock(),
                Clock.systemUTC(),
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
        this(
                httpClient,
                apiKey,
                toolRegistry,
                runStore,
                eventBus,
                workspaceManager,
                sandboxExecutor,
                maxConcurrentRuns,
                maxToolSteps,
                Config.getRunWallClock(),
                Clock.systemUTC(),
                sleeper,
                jitterSource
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
            Duration runWallClock,
            Clock clock,
            BackoffSleeper sleeper,
            DoubleSupplier jitterSource
    ) {
        this(
                httpClient,
                apiKey,
                toolRegistry,
                runStore,
                eventBus,
                workspaceManager,
                sandboxExecutor,
                maxConcurrentRuns,
                maxToolSteps,
                runWallClock,
                clock,
                sleeper,
                jitterSource,
                new InMemoryConversationStore()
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
            Duration runWallClock,
            Clock clock,
            BackoffSleeper sleeper,
            DoubleSupplier jitterSource,
            ConversationStore conversationStore
    ) {
        this(
                httpClient,
                apiKey,
                toolRegistry,
                runStore,
                eventBus,
                workspaceManager,
                sandboxExecutor,
                maxConcurrentRuns,
                maxToolSteps,
                runWallClock,
                clock,
                sleeper,
                jitterSource,
                conversationStore,
                null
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
            DoubleSupplier jitterSource,
            StubModelSettings stubModel
    ) {
        this(
                httpClient,
                apiKey,
                toolRegistry,
                runStore,
                eventBus,
                workspaceManager,
                sandboxExecutor,
                maxConcurrentRuns,
                maxToolSteps,
                Config.getRunWallClock(),
                Clock.systemUTC(),
                sleeper,
                jitterSource,
                new InMemoryConversationStore(),
                stubModel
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
            Duration runWallClock,
            Clock clock,
            BackoffSleeper sleeper,
            DoubleSupplier jitterSource,
            ConversationStore conversationStore,
            StubModelSettings stubModel
    ) {
        if (maxConcurrentRuns < 1) {
            throw new IllegalArgumentException("maxConcurrentRuns must be at least 1");
        }
        if (maxToolSteps < 1) {
            throw new IllegalArgumentException("maxToolSteps must be at least 1");
        }
        if (runWallClock == null || runWallClock.isZero() || runWallClock.isNegative()) {
            throw new IllegalArgumentException("runWallClock must be positive");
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
        this.runWallClock = runWallClock;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.conversations = new ConversationService(
                conversationStore != null ? conversationStore : new InMemoryConversationStore(),
                this.clock
        );
        this.compactor = new ConversationCompactor(Config.getConversationHistoryTokenBudget());
        this.runSemaphore = new Semaphore(maxConcurrentRuns);
        this.maxConcurrentRuns = maxConcurrentRuns;
        this.stubModel = stubModel;
        this.sleeper = sleeper != null ? sleeper : Thread::sleep;
        this.jitterSource = jitterSource != null ? jitterSource : () -> ThreadLocalRandom.current().nextDouble();
    }

    /** Whether model calls stream their output to watchers. Off until the application turns it on. */
    public void enableModelStreaming(boolean enabled) {
        this.streamModelOutput = enabled;
    }

    public AutoCloseable subscribeDeltas(String runId, RunEventBus.DeltaListener listener) {
        return eventBus.subscribeDeltas(runId, listener);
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

    /**
     * The conversation store this service appends turns to. Reading the list and opening a
     * conversation go through here so there is one place that decides what a conversation is.
     */
    public ConversationService conversations() {
        return conversations;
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
        return supplyWithPermit(queuedMs -> runStart(runId, prompt, null, null, queuedMs));
    }

    public CompletableFuture<RunResult> startAsync(String runId, String prompt, String userId) {
        if (userId == null) {
            return startAsync(runId, prompt);
        }
        return supplyWithPermit(queuedMs -> runStart(runId, prompt, userId, null, queuedMs));
    }

    /**
     * Starts a run as a new turn of an existing conversation. A blank conversation id means "start a
     * new conversation for this prompt", which is what every other start overload does.
     */
    public CompletableFuture<RunResult> startAsync(String runId, String prompt, String userId, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return startAsync(runId, prompt, userId);
        }
        return supplyWithPermit(queuedMs -> runStart(runId, prompt, userId, conversationId, queuedMs));
    }

    public CompletableFuture<RunResult> resumeAsync(String runId) {
        return resumeAsync(runId, false);
    }

    public CompletableFuture<RunResult> resumeAsync(String runId, boolean retryRunning) {
        return supplyWithPermit(queuedMs -> runResume(runId, retryRunning, null));
    }

    public CompletableFuture<RunResult> resumeAsync(String runId, boolean retryRunning, String userId) {
        if (userId == null) {
            return resumeAsync(runId, retryRunning);
        }
        return supplyWithPermit(queuedMs -> runResume(runId, retryRunning, userId));
    }

    @FunctionalInterface
    private interface CheckedRunSupplier {
        /** @param queuedMs how long the run waited in the queue for its slot, 0 when it did not wait */
        RunResult get(long queuedMs) throws Exception;
    }

    /** Runs waiting for a slot right now. */
    public int queueDepth() {
        return queuedRuns.get();
    }

    /** Runs holding a slot right now. */
    public int activeRuns() {
        return maxConcurrentRuns - runSemaphore.availablePermits();
    }

    public int maxConcurrentRuns() {
        return maxConcurrentRuns;
    }

    public int maxQueuedRuns() {
        return maxQueuedRuns;
    }

    /** For tests: how many runs may queue and for how long. */
    void configureQueue(int maxQueued, Duration wait) {
        this.maxQueuedRuns = Math.max(0, maxQueued);
        this.queueWait = wait;
    }

    /**
     * Takes a run slot, or queues for one. A caller that arrives while every slot is taken waits in
     * arrival order, up to the queue limit and the queue wait; past either it gets the same
     * RunCapacityException (a 429) it always did. A caller never jumps a queue that already exists.
     */
    private CompletableFuture<RunResult> supplyWithPermit(CheckedRunSupplier action) {
        if (queuedRuns.get() == 0 && runSemaphore.tryAcquire()) {
            return runWithHeldPermit(action, 0L);
        }
        if (maxQueuedRuns <= 0) {
            return CompletableFuture.failedFuture(new RunCapacityException(
                    DEFAULT_RETRY_AFTER_SECONDS,
                    "Too many concurrent runs in progress; retry shortly"
            ));
        }
        if (queuedRuns.incrementAndGet() > maxQueuedRuns) {
            queuedRuns.decrementAndGet();
            return CompletableFuture.failedFuture(new RunCapacityException(
                    DEFAULT_RETRY_AFTER_SECONDS,
                    "Run queue is full (" + maxQueuedRuns + " waiting); retry shortly"
            ));
        }
        long queuedAt = System.nanoTime();
        Duration wait = queueWait;
        try {
            return CompletableFuture.supplyAsync(() -> {
                boolean got;
                try {
                    got = runSemaphore.tryAcquire(wait.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CompletionException(e);
                } finally {
                    queuedRuns.decrementAndGet();
                }
                if (!got) {
                    throw new CompletionException(new RunCapacityException(
                            DEFAULT_RETRY_AFTER_SECONDS,
                            "Waited " + wait.toSeconds() + "s in the run queue without a free slot; retry shortly"
                    ));
                }
                long queuedMs = (System.nanoTime() - queuedAt) / 1_000_000L;
                try {
                    return action.get(queuedMs);
                } catch (Exception e) {
                    throw new CompletionException(e);
                } finally {
                    runSemaphore.release();
                }
            }, VIRTUAL_EXECUTOR);
        } catch (RuntimeException | Error e) {
            queuedRuns.decrementAndGet();
            return CompletableFuture.failedFuture(e);
        }
    }

    private CompletableFuture<RunResult> runWithHeldPermit(CheckedRunSupplier action, long queuedMs) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return action.get(queuedMs);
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

    public CompletableFuture<List<RunRecord>> listRunsAsync(String userId, Integer limit) {
        if (limit == null) {
            return listRunsAsync(userId);
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                return listRuns(userId, limit);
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

    public CompletableFuture<RunRecord> cancelRunAsync(String runId, String userId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return cancelRun(runId, userId);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, VIRTUAL_EXECUTOR);
    }

    public List<RunRecord> listRuns() {
        return listRuns(null, null);
    }

    public List<RunRecord> listRuns(String userId) {
        return listRuns(userId, null);
    }

    public List<RunRecord> listRuns(String userId, Integer limit) {
        if (limit != null && limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        List<RunRecord> all = runStore.listAll();
        List<RunRecord> filtered = new ArrayList<>();
        for (RunRecord record : all) {
            if (userId == null || userId.equals(record.userId)) {
                filtered.add(record);
                if (limit != null && filtered.size() >= limit) {
                    break;
                }
            }
        }
        return filtered;
    }

    public RunRecord cancelRun(String runId, String userId) {
        RunRecord existing = getRun(runId, userId);
        if (isFinished(existing)) {
            return existing;
        }
        ActiveRun active = activeRuns.get(runId);
        if (active != null) {
            // Stop the work first, then write the cancellation down before answering. The run thread
            // writes its own ending when it notices the flag, but it can be inside a tool or a model
            // call for as long as that takes, and an answer that says cancelled while the disk still
            // says running is a lie about the one thing the caller asked about.
            active.cancel();
            return recordCancellation(existing);
        }
        try (RunStore.RunLock ignored = runStore.acquireLock(runId)) {
            RunRecord reloaded = getRun(runId, userId);
            if (isFinished(reloaded)) {
                return reloaded;
            }
            return recordCancellation(reloaded);
        }
    }

    private static boolean isFinished(RunRecord record) {
        return record.status == RunStatus.COMPLETED || record.status == RunStatus.CANCELLED;
    }

    /**
     * Marks a run cancelled and writes that down: state, sandbox, the event a reader sees, and the
     * turn's outcome. Both the in-flight and the idle path go through here, so a cancelled answer
     * always has a cancelled record behind it.
     */
    private RunRecord recordCancellation(RunRecord record) {
        record.status = RunStatus.CANCELLED;
        record.error = "Run cancelled by user";
        record.endedAt = clock.millis();
        releaseSandbox(record);
        emitEvent(record, new TraceEvent(
                clock.millis(),
                "ev-err-" + System.nanoTime(),
                "error",
                0,
                "run cancelled",
                null, null, null, null, null, null, null,
                record.error
        ));
        saveState(record);
        recordTurnOutcome(record);
        return record;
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
        return start(runId, prompt, userId, null);
    }

    public RunResult start(String runId, String prompt, String userId, String conversationId) throws Exception {
        acquireRunPermit();
        try {
            return runStart(runId, prompt, userId, conversationId);
        } finally {
            runSemaphore.release();
        }
    }

    private RunResult runStart(String runId, String prompt, String userId, String conversationId) throws Exception {
        return runStart(runId, prompt, userId, conversationId, 0L);
    }

    private RunResult runStart(String runId, String prompt, String userId, String conversationId, long queuedMs)
            throws Exception {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }

        try (RunStore.RunLock ignored = runStore.acquireLock(runId)) {
            ConversationRecord conversation = (conversationId == null || conversationId.isBlank())
                    ? conversations.create(userId, prompt)
                    : conversations.require(conversationId, userId);
            Turn turn = conversations.startTurn(conversation.conversationId, runId, prompt);

            RunRecord record = new RunRecord(runId, prompt);
            record.admittedAt = clock.millis();
            record.startedAt = record.admittedAt;
            record.queueWaitMs = queuedMs;
            record.userId = userId;
            record.conversationId = conversation.conversationId;
            record.turnId = turn.turnId();
            saveState(record);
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
            record.startedAt = clock.millis();
        }
        ActiveRun active = new ActiveRun();
        activeRuns.put(record.runId, active);
        long deadlineMs = clock.millis() + runWallClock.toMillis();
        activeDeadlineMs.set(deadlineMs);
        if (streamModelOutput && stubModel == null) {
            String streamRunId = record.runId;
            activeDeltaSink.set((kind, text) -> eventBus.publishDelta(streamRunId, kind, text));
        }
        try {
            while (record.step < maxToolSteps) {
                if (active.cancelled.get()) {
                    return failCancelled(record);
                }
                checkWallClock(deadlineMs);

                ArrayNode pendingOutputs = null;
                if (record.currentToolCalls != null && !record.currentToolCalls.isEmpty()) {
                    pendingOutputs = executeAndCheckpointToolCalls(record, retryRunning, active, deadlineMs);
                }

                if (active.cancelled.get()) {
                    return failCancelled(record);
                }
                checkWallClock(deadlineMs);

                int stepNumber = record.step + 1;
                emitEvent(record, new TraceEvent(
                        clock.millis(),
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

                ObjectNode body = mapper.createObjectNode();
                body.put("model", "gpt-4o-mini");
                body.put("instructions", INSTRUCTIONS);
                if (!toolRegistry.isEmpty()) {
                    body.set("tools", toolRegistry.toToolsJson(mapper));
                }
                String reqMeta = "gpt-4o-mini";
                if (record.lastResponseId == null) {
                    setSeedInput(body, record);
                } else {
                    body.put("previous_response_id", record.lastResponseId);
                    body.set("input", pendingOutputs);
                    reqMeta = "previous_response_id " + record.lastResponseId;
                }

                long reqStart = clock.millis();
                if (record.firstModelCallAt == 0L) {
                    record.firstModelCallAt = reqStart;
                }
                JsonNode root = sendResponsesRequest(body);
                eventBus.clearPartial(record.runId);
                long reqLatencyMs = Math.max(0L, clock.millis() - reqStart);

                if (active.cancelled.get()) {
                    return failCancelled(record);
                }

                JsonNode usage = root.path("usage");
                Integer tokensIn = usage.has("input_tokens") ? usage.path("input_tokens").asInt() : null;
                Integer tokensOut = usage.has("output_tokens") ? usage.path("output_tokens").asInt() : null;
                if (tokensIn != null) {
                    record.totalTokens += tokensIn;
                }
                if (tokensOut != null) {
                    record.totalTokens += tokensOut;
                }
                emitEvent(record, new TraceEvent(
                        clock.millis(),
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
                    emitEvent(record, new TraceEvent(
                            clock.millis(),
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
                    record.endedAt = clock.millis();
                    releaseSandbox(record);
                    saveState(record);
                    recordTurnOutcome(record);
                    return new RunResult(record.runId, record.finalResponse);
                }

                record.lastResponseId = root.path("id").asText();
                record.currentToolCalls = nextCalls;
                for (ToolCall tc : nextCalls) {
                    emitEvent(record, buildToolTraceEvent(tc, null));
                }
                record.step++;
                record.status = RunStatus.RUNNING;
                saveState(record);
            }

            throw new RuntimeException("Exceeded max tool call steps (" + maxToolSteps + ")");
        } catch (CancellationException cancelledEx) {
            throw cancelledEx;
        } catch (Exception e) {
            if (active.cancelled.get()) {
                return failCancelled(record);
            }
            record.status = RunStatus.FAILED;
            record.error = e.getMessage();
            record.endedAt = clock.millis();
            releaseSandbox(record);
            emitEvent(record, new TraceEvent(
                    clock.millis(),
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
            saveState(record);
            recordTurnOutcome(record);
            throw e;
        } finally {
            activeDeadlineMs.remove();
            activeDeltaSink.remove();
            eventBus.clearPartial(record.runId);
            activeRuns.remove(record.runId, active);
        }
    }

    private void checkWallClock(long deadlineMs) {
        if (clock.millis() >= deadlineMs) {
            throw new RuntimeException("Run exceeded wall-clock limit (" + runWallClock.toSeconds() + "s)");
        }
    }

    private RunResult failCancelled(RunRecord record) {
        releaseSandbox(record);
        emitEvent(record, new TraceEvent(
                clock.millis(),
                "ev-err-" + System.nanoTime(),
                "error",
                0,
                "run cancelled",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "Run cancelled by user"
        ));
        record.status = RunStatus.CANCELLED;
        record.error = "Run cancelled by user";
        record.endedAt = clock.millis();
        saveState(record);
        recordTurnOutcome(record);
        throw new CancellationException("Run cancelled by user");
    }

    protected JsonNode sendResponsesRequest(ObjectNode body) throws Exception {
        if (stubModel != null) {
            return stubResponse();
        }

        java.util.function.BiConsumer<String, String> sink = activeDeltaSink.get();
        if (sink != null) {
            return streamResponsesRequest(body, sink);
        }

        Long deadline = activeDeadlineMs.get();
        long remainingMs = deadline != null ? Math.max(1L, deadline - clock.millis()) : 60_000L;
        HttpRequest request = HttpRequest.newBuilder()
                .uri(RESPONSES_URI)
                .timeout(Duration.ofMillis(Math.min(60_000L, Math.max(1_000L, remainingMs))))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();

        for (int attempt = 0; ; attempt++) {
            if (deadline != null && clock.millis() >= deadline) {
                throw new RuntimeException("Run exceeded wall-clock limit (" + runWallClock.toSeconds() + "s)");
            }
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
            if (deadline != null && clock.millis() + delayMs >= deadline) {
                throw new RuntimeException("Run exceeded wall-clock limit (" + runWallClock.toSeconds() + "s)");
            }
            try {
                sleeper.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
        }
    }

    /**
     * The same call with stream=true: the model's text and reasoning go to the sink as they arrive,
     * and the finished response object (the same shape the plain call returns) is the result. A
     * stream that ends without a finished response is an error, never a half answer.
     */
    private JsonNode streamResponsesRequest(ObjectNode body, java.util.function.BiConsumer<String, String> sink)
            throws Exception {
        ObjectNode streamBody = body.deepCopy();
        streamBody.put("stream", true);

        Long deadline = activeDeadlineMs.get();
        long remainingMs = deadline != null ? Math.max(1L, deadline - clock.millis()) : 60_000L;
        HttpRequest request = HttpRequest.newBuilder()
                .uri(RESPONSES_URI)
                .timeout(Duration.ofMillis(Math.min(60_000L, Math.max(1_000L, remainingMs))))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(streamBody)))
                .build();

        for (int attempt = 0; ; attempt++) {
            if (deadline != null && clock.millis() >= deadline) {
                throw new RuntimeException("Run exceeded wall-clock limit (" + runWallClock.toSeconds() + "s)");
            }
            HttpResponse<InputStream> response = sendStreamingRequest(request);
            int status = response.statusCode();

            if (status >= 200 && status < 300) {
                try (InputStream in = response.body()) {
                    return readResponseStream(in, sink, deadline);
                }
            }

            String errorBody;
            try (InputStream in = response.body()) {
                errorBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!RETRYABLE_STATUS_CODES.contains(status) || attempt >= MAX_HTTP_RETRIES) {
                throw new RuntimeException("OpenAI API error (" + status + "): " + errorBody);
            }
            long delayMs = computeBackoffMs(attempt, response);
            if (deadline != null && clock.millis() + delayMs >= deadline) {
                throw new RuntimeException("Run exceeded wall-clock limit (" + runWallClock.toSeconds() + "s)");
            }
            try {
                sleeper.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
        }
    }

    /** The streaming send, separate so a test can hand back a canned event stream. */
    protected HttpResponse<InputStream> sendStreamingRequest(HttpRequest request) throws Exception {
        return httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    /** Reads server-sent events from a Responses API stream and returns the finished response object. */
    JsonNode readResponseStream(InputStream in, java.util.function.BiConsumer<String, String> sink, Long deadline)
            throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder data = new StringBuilder();
        JsonNode finished = null;
        String line;
        while ((line = reader.readLine()) != null) {
            if (deadline != null && clock.millis() >= deadline) {
                throw new RuntimeException("Run exceeded wall-clock limit (" + runWallClock.toSeconds() + "s)");
            }
            if (line.isEmpty()) {
                JsonNode done = handleStreamEvent(data.toString(), sink);
                data.setLength(0);
                if (done != null) {
                    finished = done;
                }
            } else if (line.startsWith("data:")) {
                if (data.length() > 0) {
                    data.append('\n');
                }
                data.append(line.substring(5).stripLeading());
            }
        }
        if (data.length() > 0) {
            JsonNode done = handleStreamEvent(data.toString(), sink);
            if (done != null) {
                finished = done;
            }
        }
        if (finished == null) {
            throw new RuntimeException("The model stream ended without a completed response");
        }
        return finished;
    }

    private JsonNode handleStreamEvent(String data, java.util.function.BiConsumer<String, String> sink)
            throws IOException {
        if (data.isBlank() || "[DONE]".equals(data.trim())) {
            return null;
        }
        JsonNode event = mapper.readTree(data);
        switch (event.path("type").asText()) {
            case "response.output_text.delta" -> sink.accept("text", event.path("delta").asText(""));
            case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" ->
                    sink.accept("reasoning", event.path("delta").asText(""));
            case "response.completed", "response.incomplete" -> {
                return event.path("response");
            }
            case "response.failed" -> throw new RuntimeException(
                    "OpenAI API error: " + event.path("response").path("error").path("message").asText("response failed"));
            case "error" -> throw new RuntimeException(
                    "OpenAI API error: " + event.path("message").asText(event.path("error").path("message").asText("stream error")));
            default -> { }
        }
        return null;
    }

    /**
     * The stub provider's answer: the shape the real Responses API returns, after a fixed wait, with
     * a fixed token count, so a load test measures this service and nothing upstream of it.
     */
    private JsonNode stubResponse() throws InterruptedException {
        try {
            sleeper.sleep(stubModel.delayMs());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }

        ObjectNode root = mapper.createObjectNode();
        root.put("id", "resp_stub_" + stubCalls.incrementAndGet());
        root.put("object", "response");
        root.put("status", "completed");
        ObjectNode message = root.putArray("output").addObject();
        message.put("type", "message");
        message.put("role", "assistant");
        message.putArray("content").addObject()
                .put("type", "output_text")
                .put("text", STUB_RESPONSE_TEXT);
        ObjectNode usage = root.putObject("usage");
        usage.put("input_tokens", stubModel.inputTokens());
        usage.put("output_tokens", stubModel.outputTokens());
        usage.put("total_tokens", stubModel.inputTokens() + stubModel.outputTokens());
        return root;
    }

    private long computeBackoffMs(int attempt, HttpResponse<?> response) {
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

    private ArrayNode executeAndCheckpointToolCalls(
            RunRecord record,
            boolean retryRunning,
            ActiveRun active,
            long deadlineMs
    ) {
        ArrayNode outputs = mapper.createArrayNode();
        for (int i = 0; i < record.currentToolCalls.size(); i++) {
            if (active.cancelled.get()) {
                return outputs;
            }
            checkWallClock(deadlineMs);
            ToolCall call = record.currentToolCalls.get(i);
            String result;
            boolean failed;

            if (call.status() == ToolCallStatus.COMPLETED || call.status() == ToolCallStatus.FAILED) {
                result = call.output();
                failed = call.status() == ToolCallStatus.FAILED;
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
                saveState(record);
                emitEvent(record, buildToolTraceEvent(running, null));

                long toolStart = clock.millis();
                if (record.firstToolCallAt == 0L) {
                    record.firstToolCallAt = toolStart;
                }
                ToolOutcome outcome = runTool(record, call.name(), call.arguments(), active);
                long toolLatencyMs = Math.max(0L, clock.millis() - toolStart);
                result = outcome.output();
                failed = outcome.failed() || active.cancelled.get();

                ToolCallStatus finalToolStatus = failed
                        ? ToolCallStatus.FAILED
                        : ToolCallStatus.COMPLETED;
                ToolCall finished = new ToolCall(
                        call.callId(),
                        call.name(),
                        call.arguments(),
                        finalToolStatus,
                        result
                );
                record.currentToolCalls.set(i, finished);
                emitEvent(record, buildToolTraceEvent(finished, toolLatencyMs));
                saveState(record);
                if (active.cancelled.get()) {
                    return outputs;
                }
            }

            ObjectNode outputItem = mapper.createObjectNode();
            outputItem.put("type", "function_call_output");
            outputItem.put("call_id", call.callId());
            outputItem.put("output", failed ? FAILED_TOOL_OUTPUT_PREFIX + result : result);
            outputs.add(outputItem);
        }
        return outputs;
    }

    private ToolOutcome runTool(RunRecord record, String name, String rawArgs, ActiveRun active) {
        Tool tool = toolRegistry.get(name);
        if (tool == null) {
            return new ToolOutcome("Unknown tool: " + name, true);
        }
        StdoutBatcher stdoutBatcher = new StdoutBatcher(record);
        try {
            JsonNode args = (rawArgs == null || rawArgs.isBlank())
                    ? mapper.createObjectNode()
                    : mapper.readTree(rawArgs);
            Path workspace = workspaceFor(record);
            Tool.Context context = new Tool.Context(
                    record.runId,
                    workspace,
                    stdoutBatcher::append,
                    hook -> active.cancelHook.set(hook),
                    active.cancelled::get,
                    containerRef -> {
                        if (record.sandboxReadyAt == 0L) {
                            record.sandboxReadyAt = clock.millis();
                        }
                    },
                    waitedMs -> record.sandboxWaitMs += waitedMs
            );
            String output = tool.handler().apply(context, args);
            return new ToolOutcome(output == null ? "" : output, tool.isFailure(output));
        } catch (Exception e) {
            return new ToolOutcome("Tool error: " + e.getMessage(), true);
        } finally {
            active.cancelHook.set(null);
            stdoutBatcher.flush();
        }
    }

    /**
     * The workspace belongs to the conversation, so the second turn of a conversation starts where the
     * first one left off. A record from before conversations existed still resolves by run id.
     */
    private Path workspaceFor(RunRecord record) {
        if (record.conversationId != null && !record.conversationId.isBlank()) {
            return workspaceManager.ensureConversationWorkspace(record.conversationId);
        }
        return workspaceManager.ensureWorkspace(record.runId);
    }

    /**
     * Copies the outcome of a run onto its turn. The run record stays the authority for the execution;
     * a conversation store that cannot be written must not fail a run that already finished.
     */
    private void recordTurnOutcome(RunRecord record) {
        if (record.conversationId == null || record.turnId == null) {
            return;
        }
        try {
            conversations.finishTurn(
                    record.conversationId,
                    record.turnId,
                    record.status,
                    record.finalResponse,
                    record.error
            );
        } catch (RuntimeException e) {
            System.err.println("Could not record the outcome of run " + record.runId + ": " + e.getMessage());
        }
    }

    /**
     * The first model call of a turn carries the conversation so far: what the user asked and what the
     * assistant answered, and nothing else. Tool calls and their output belong to the run that made
     * them; replaying them would grow every later turn's context with results it cannot act on.
     *
     * A conversation that will not load, or a turn with nothing behind it, falls back to the prompt on
     * its own rather than failing the run over history.
     */
    private void setSeedInput(ObjectNode body, RunRecord record) {
        if (record.conversationId == null || record.turnId == null) {
            body.put("input", record.prompt);
            return;
        }
        List<Turn> prior;
        try {
            prior = conversations.priorTurns(record.conversationId, record.turnId);
        } catch (RuntimeException e) {
            System.err.println("Could not read the history of conversation " + record.conversationId
                    + ": " + e.getMessage());
            body.put("input", record.prompt);
            return;
        }
        if (prior.isEmpty()) {
            body.put("input", record.prompt);
            return;
        }

        ConversationCompactor.Compaction compaction = compactor.compact(prior);
        ArrayNode items = mapper.createArrayNode();
        if (compaction.summary() != null) {
            items.add(messageItem("system", compaction.summary()));
        }
        for (Turn turn : compaction.verbatimTurns()) {
            items.add(messageItem("user", turn.prompt()));
            items.add(messageItem("assistant", turn.response()));
        }
        items.add(messageItem("user", record.prompt));
        body.set("input", items);
    }

    private ObjectNode messageItem(String role, String text) {
        ObjectNode item = mapper.createObjectNode();
        item.put("type", "message");
        item.put("role", role);
        ObjectNode part = item.putArray("content").addObject();
        part.put("type", "assistant".equals(role) ? "output_text" : "input_text");
        part.put("text", text == null ? "" : text);
        return item;
    }

    /** What one tool call produced, and whether the tool says that was a failure. */
    private record ToolOutcome(String output, boolean failed) {}

    private final class StdoutBatcher {
        private final RunRecord record;
        private final StringBuilder pending = new StringBuilder();
        private long lastFlushMs = 0L;

        StdoutBatcher(RunRecord record) {
            this.record = record;
        }

        void append(String chunk) {
            if (chunk == null || chunk.isEmpty()) {
                return;
            }
            pending.append(chunk);
            long now = clock.millis();
            if (now - lastFlushMs >= 250L || pending.length() >= 1024) {
                flushAt(now);
            }
        }

        void flush() {
            flushAt(clock.millis());
        }

        private void flushAt(long now) {
            if (pending.isEmpty()) {
                return;
            }
            String text = pending.toString();
            pending.setLength(0);
            lastFlushMs = now;
            emitEvent(record, new TraceEvent(
                    clock.millis(),
                    "ev-stdout-" + System.nanoTime(),
                    "stdout",
                    3,
                    "stdout",
                    text,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null
            ));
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

    /**
     * A sandbox that refuses to pretend. A service built without a real executor can still list runs
     * and answer questions about them, but a command that would need a container fails here instead
     * of reporting exit code 0 for work that never happened.
     */
    static SandboxExecutor noopSandboxExecutor() {
        return new SandboxExecutor() {
            @Override
            public ExecutionResult execute(String runId, Path workspace, String command, Duration timeout) {
                throw new UnsupportedOperationException(
                        "no sandbox executor is configured for this service, so run_command cannot run: " + command);
            }

            @Override
            public void release(String runId) {}

            @Override
            public int sweepOrphans(Set<String> liveRunIds) {
                return 0;
            }
        };
    }

    private void saveState(RunRecord record) {
        record.lastHeartbeatAt = clock.millis();
        runStore.save(record);
        eventBus.publish(snapshotOf(record));
    }

    private void emitEvent(RunRecord record, TraceEvent event) {
        if (record.events == null) {
            record.events = new ArrayList<>();
        }
        upsertInMemory(record.events, event);
        runStore.appendEvent(record.runId, event);
        eventBus.publish(snapshotOf(record));
    }

    private TraceEvent buildToolTraceEvent(ToolCall call, Long latencyMs) {
        return new TraceEvent(
                clock.millis(),
                "ev-tool-" + call.callId(),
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
    }

    private static void upsertInMemory(List<TraceEvent> events, TraceEvent event) {
        if (event.id() != null && !event.id().isBlank()) {
            for (int idx = 0; idx < events.size(); idx++) {
                if (event.id().equals(events.get(idx).id())) {
                    events.set(idx, event);
                    return;
                }
            }
        }
        events.add(event);
    }

    private static RunRecord snapshotOf(RunRecord source) {
        RunRecord copy = new RunRecord();
        copy.runId = source.runId;
        copy.userId = source.userId;
        copy.conversationId = source.conversationId;
        copy.turnId = source.turnId;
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
        copy.admittedAt = source.admittedAt;
        copy.sandboxReadyAt = source.sandboxReadyAt;
        copy.sandboxWaitMs = source.sandboxWaitMs;
        copy.queueWaitMs = source.queueWaitMs;
        copy.firstModelCallAt = source.firstModelCallAt;
        copy.firstToolCallAt = source.firstToolCallAt;
        copy.lastHeartbeatAt = source.lastHeartbeatAt;
        copy.endedAt = source.endedAt;
        copy.totalTokens = source.totalTokens;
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

package com.agent.app.services;

import com.agent.app.config.Config;
import com.agent.app.metrics.HarnessMetrics;
import com.agent.app.conversations.ConversationCompactor;
import com.agent.app.conversations.ConversationRecord;
import com.agent.app.conversations.ConversationService;
import com.agent.app.conversations.ConversationStore;
import com.agent.app.conversations.InMemoryConversationStore;
import com.agent.app.conversations.Turn;
import com.agent.app.runs.Failures;
import com.agent.app.runs.FencedRunException;
import com.agent.app.runs.InMemoryRunStore;
import com.agent.app.runs.LeaseConflictException;
import com.agent.app.runs.RunEventBus;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunRecord.ToolCall;
import com.agent.app.runs.RunRecord.ToolCallStatus;
import com.agent.app.runs.RunRecord.TraceEvent;
import com.agent.app.runs.RunStatus;
import com.agent.app.runs.RunStore;
import com.agent.app.tools.SandboxExecutor;
import com.agent.app.tools.Tool;
import com.agent.app.telemetry.Telemetry;
import com.agent.app.tools.ToolRegistry;
import com.agent.app.workspace.WorkspaceManager;
import com.agent.app.workspace.WorkspaceSnapshotStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public class LLMService {

    public record RunResult(String runId, String response) {}

    /** How a failed tool call is handed back to the model, so it cannot read the result as success. */
    static final String FAILED_TOOL_OUTPUT_PREFIX = "TOOL FAILED\n";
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
            Use git_commit to commit work in the workspace repository; a commit stays local and never leaves the machine.
            Use git_push only when the user asked for that branch to be pushed, and never to a remote the user did not
            name: it pushes one branch with the harness's GIT_PUSH_TOKEN and refuses when no token is configured.
            Never tell the user a commit is on GitHub unless git_push in this run reported it pushed.
            Use get_diff to see what a run changed, and report that diff instead of describing what you meant to change.
            Use get_current_time when a run needs the actual time rather than a guess.
            """;
    private static final Executor VIRTUAL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final class ActiveRun {
        final long fencingToken;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean fenced = new AtomicBoolean(false);
        /**
         * Set when the process itself is going away rather than the user asking for the run to stop.
         * Both end the work the same way; only the record differs, because one can be resumed and the
         * other was the caller's own decision.
         */
        final AtomicBoolean interrupted = new AtomicBoolean(false);
        final AtomicReference<Runnable> cancelHook = new AtomicReference<>();

        ActiveRun(long fencingToken) {
            this.fencingToken = fencingToken;
        }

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

        void fenceOut() {
            fenced.set(true);
            cancel();
        }
    }

    private final ObjectMapper mapper;
    private final ModelProvider provider;
    private final ToolRegistry toolRegistry;
    private final RunStore runStore;
    private final RunEventBus eventBus;
    private final WorkspaceManager workspaceManager;
    private final WorkspaceSnapshotStore workspaceSnapshots;
    private final ConversationService conversations;
    private final ConversationCompactor compactor;
    private final SandboxExecutor sandboxExecutor;
    private final int maxToolSteps;
    private final Duration runWallClock;
    private final Clock clock;
    private final RunAdmission admission;
    private final TraceRecorder trace;
    private final ConcurrentHashMap<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();
    private volatile boolean streamModelOutput = false;

    /** A service with everything defaulted and the model provider Config names. */
    public LLMService() {
        this(new ToolRegistry());
    }

    public LLMService(ToolRegistry toolRegistry) {
        this(toolRegistry, new InMemoryRunStore());
    }

    public LLMService(ToolRegistry toolRegistry, RunStore runStore) {
        this(toolRegistry, runStore, ModelProviders.fromConfig());
    }

    public LLMService(ModelProvider provider) {
        this(new ToolRegistry(), new InMemoryRunStore(), provider);
    }

    public LLMService(ToolRegistry toolRegistry, ModelProvider provider) {
        this(toolRegistry, new InMemoryRunStore(), provider);
    }

    public LLMService(ToolRegistry toolRegistry, RunStore runStore, ModelProvider provider) {
        this(toolRegistry, runStore, new RunEventBus(), new WorkspaceManager(), noopSandboxExecutor(), provider);
    }

    public LLMService(ToolRegistry toolRegistry, RunStore runStore, int maxConcurrentRuns, ModelProvider provider) {
        this(
                toolRegistry,
                runStore,
                new RunEventBus(),
                new WorkspaceManager(),
                noopSandboxExecutor(),
                new InMemoryConversationStore(),
                maxConcurrentRuns,
                Config.getMaxToolSteps(),
                Config.getRunWallClock(),
                Clock.systemUTC(),
                null,
                provider
        );
    }

    public LLMService(
            ToolRegistry toolRegistry,
            RunStore runStore,
            RunEventBus eventBus,
            WorkspaceManager workspaceManager,
            SandboxExecutor sandboxExecutor,
            ModelProvider provider
    ) {
        this(
                toolRegistry,
                runStore,
                eventBus,
                workspaceManager,
                sandboxExecutor,
                new InMemoryConversationStore(),
                provider
        );
    }

    public LLMService(
            ToolRegistry toolRegistry,
            RunStore runStore,
            WorkspaceManager workspaceManager,
            SandboxExecutor sandboxExecutor,
            ConversationStore conversationStore,
            ModelProvider provider
    ) {
        this(toolRegistry, runStore, new RunEventBus(), workspaceManager, sandboxExecutor, conversationStore, provider);
    }

    public LLMService(
            ToolRegistry toolRegistry,
            RunStore runStore,
            RunEventBus eventBus,
            WorkspaceManager workspaceManager,
            SandboxExecutor sandboxExecutor,
            ConversationStore conversationStore,
            ModelProvider provider
    ) {
        this(
                toolRegistry,
                runStore,
                eventBus,
                workspaceManager,
                sandboxExecutor,
                conversationStore,
                Config.getMaxConcurrentRuns(),
                Config.getMaxToolSteps(),
                Config.getRunWallClock(),
                Clock.systemUTC(),
                null,
                provider
        );
    }

    public LLMService(
            ToolRegistry toolRegistry,
            RunStore runStore,
            RunEventBus eventBus,
            WorkspaceManager workspaceManager,
            SandboxExecutor sandboxExecutor,
            ConversationStore conversationStore,
            AdmissionBackend admissionBackend,
            ModelProvider provider
    ) {
        this(
                toolRegistry,
                runStore,
                eventBus,
                workspaceManager,
                null,
                sandboxExecutor,
                conversationStore,
                Config.getMaxConcurrentRuns(),
                Config.getMaxToolSteps(),
                Config.getRunWallClock(),
                Clock.systemUTC(),
                admissionBackend,
                provider
        );
    }

    public LLMService(
            ToolRegistry toolRegistry,
            RunStore runStore,
            RunEventBus eventBus,
            WorkspaceManager workspaceManager,
            WorkspaceSnapshotStore workspaceSnapshots,
            SandboxExecutor sandboxExecutor,
            ConversationStore conversationStore,
            AdmissionBackend admissionBackend,
            ModelProvider provider
    ) {
        this(
                toolRegistry,
                runStore,
                eventBus,
                workspaceManager,
                workspaceSnapshots,
                sandboxExecutor,
                conversationStore,
                Config.getMaxConcurrentRuns(),
                Config.getMaxToolSteps(),
                Config.getRunWallClock(),
                Clock.systemUTC(),
                admissionBackend,
                provider
        );
    }

    LLMService(
            ToolRegistry toolRegistry,
            RunStore runStore,
            RunEventBus eventBus,
            WorkspaceManager workspaceManager,
            SandboxExecutor sandboxExecutor,
            ConversationStore conversationStore,
            int maxConcurrentRuns,
            int maxToolSteps,
            Duration runWallClock,
            Clock clock,
            ModelProvider provider
    ) {
        this(
                toolRegistry,
                runStore,
                eventBus,
                workspaceManager,
                null,
                sandboxExecutor,
                conversationStore,
                maxConcurrentRuns,
                maxToolSteps,
                runWallClock,
                clock,
                null,
                provider
        );
    }

    LLMService(
            ToolRegistry toolRegistry,
            RunStore runStore,
            RunEventBus eventBus,
            WorkspaceManager workspaceManager,
            SandboxExecutor sandboxExecutor,
            ConversationStore conversationStore,
            int maxConcurrentRuns,
            int maxToolSteps,
            Duration runWallClock,
            Clock clock,
            AdmissionBackend admissionBackend,
            ModelProvider provider
    ) {
        this(
                toolRegistry,
                runStore,
                eventBus,
                workspaceManager,
                null,
                sandboxExecutor,
                conversationStore,
                maxConcurrentRuns,
                maxToolSteps,
                runWallClock,
                clock,
                admissionBackend,
                provider
        );
    }

    /**
     * Everything the service runs on, and the provider it calls. This is the one place the invariants
     * are checked; every other constructor ends up here.
     */
    LLMService(
            ToolRegistry toolRegistry,
            RunStore runStore,
            RunEventBus eventBus,
            WorkspaceManager workspaceManager,
            WorkspaceSnapshotStore workspaceSnapshots,
            SandboxExecutor sandboxExecutor,
            ConversationStore conversationStore,
            int maxConcurrentRuns,
            int maxToolSteps,
            Duration runWallClock,
            Clock clock,
            AdmissionBackend admissionBackend,
            ModelProvider provider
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
        if (provider == null) {
            throw new IllegalArgumentException("modelProvider must not be null");
        }
        this.mapper = new ObjectMapper();
        this.provider = provider;
        this.toolRegistry = toolRegistry;
        this.runStore = runStore;
        this.eventBus = eventBus;
        this.workspaceManager = workspaceManager != null ? workspaceManager : new WorkspaceManager();
        this.workspaceSnapshots = workspaceSnapshots;
        this.sandboxExecutor = sandboxExecutor != null ? sandboxExecutor : noopSandboxExecutor();
        this.maxToolSteps = maxToolSteps;
        this.runWallClock = runWallClock;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.conversations = new ConversationService(
                conversationStore != null ? conversationStore : new InMemoryConversationStore(),
                this.clock
        );
        this.compactor = new ConversationCompactor(Config.getConversationHistoryTokenBudget());
        this.admission = new RunAdmission(
                maxConcurrentRuns,
                Config.getMaxRunsPerUser(),
                VIRTUAL_EXECUTOR,
                admissionBackend,
                Config.getAdmissionSlotTtl(),
                this.clock
        );
        this.trace = new TraceRecorder(runStore, eventBus, this.clock);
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

    public AutoCloseable subscribeRunUpdates(String runId, RunEventBus.UpdateListener listener) {
        return eventBus.subscribeUpdates(runId, listener);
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
        return admission.submit(null, runId, queuedMs -> runStart(runId, prompt, null, null, queuedMs));
    }

    public CompletableFuture<RunResult> startAsync(String runId, String prompt, String userId) {
        if (userId == null) {
            return startAsync(runId, prompt);
        }
        return admission.submit(userId, runId, queuedMs -> runStart(runId, prompt, userId, null, queuedMs));
    }

    /**
     * Starts a run as a new turn of an existing conversation. A blank conversation id means "start a
     * new conversation for this prompt", which is what every other start overload does.
     */
    public CompletableFuture<RunResult> startAsync(String runId, String prompt, String userId, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return startAsync(runId, prompt, userId);
        }
        return admission.submit(userId, runId, queuedMs -> runStart(runId, prompt, userId, conversationId, queuedMs));
    }

    public CompletableFuture<RunResult> resumeAsync(String runId) {
        return resumeAsync(runId, false);
    }

    public CompletableFuture<RunResult> resumeAsync(String runId, boolean retryRunning) {
        return admission.submit(null, runId, queuedMs -> runResume(runId, retryRunning, null, queuedMs));
    }

    public CompletableFuture<RunResult> resumeAsync(String runId, boolean retryRunning, String userId) {
        if (userId == null) {
            return resumeAsync(runId, retryRunning);
        }
        return admission.submit(userId, runId, queuedMs -> runResume(runId, retryRunning, userId, queuedMs));
    }

    /** Runs waiting for a slot right now. */
    public int queueDepth() {
        return admission.queueDepth();
    }

    /** Runs holding a slot right now. */
    public int activeRuns() {
        return admission.activeRuns();
    }

    public int maxConcurrentRuns() {
        return admission.maxConcurrentRuns();
    }

    /** The most runs one user may have in flight, 0 when there is no per-user cap. */
    public int maxRunsPerUser() {
        return admission.maxRunsPerUser();
    }

    /** Runs this user holds right now, queued ones included. */
    public int activeRunsFor(String userId) {
        return admission.activeRunsFor(userId);
    }

    public int maxQueuedRuns() {
        return admission.maxQueuedRuns();
    }

    /** For tests: the per-user cap. */
    void configurePerUserCap(int maxRunsPerUser) {
        admission.configurePerUserCap(maxRunsPerUser);
    }

    /** For tests: how many runs may queue and for how long. */
    void configureQueue(int maxQueued, Duration wait) {
        admission.configureQueue(maxQueued, wait);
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

    public CompletableFuture<RunStore.ReplaySlice> getRunReplayAsync(String runId, Long afterCursor, String userId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return getRunReplay(runId, afterCursor, userId);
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
        return runStore.listRecent(userId, limit);
    }

    /** The caller's runs that failed, newest first: what the errors view reads. */
    public List<RunRecord> listFailures(String userId, Integer limit) {
        if (limit != null && limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        return runStore.listRecentFailures(userId, limit);
    }

    public CompletableFuture<List<RunRecord>> listFailuresAsync(String userId, Integer limit) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return listFailures(userId, limit);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, VIRTUAL_EXECUTOR);
    }

    /**
     * Puts a failure on a run from outside the run's own worker: a request that broke on its way out
     * of the API, or a run another instance stopped. Only the first failure is kept, because a run
     * has one reason it died and a second one would overwrite the cause with a symptom.
     */
    public void noteFailure(String runId, Throwable cause) {
        if (runId == null || runId.isBlank() || cause == null) {
            return;
        }
        try {
            runStore.load(runId).ifPresent(record -> {
                if (record.failure != null) {
                    return;
                }
                record.failure = Failures.of(cause, Failures.kindOf(cause), record.step, clock.millis());
                if (record.error == null || record.error.isBlank()) {
                    record.error = cause.getMessage();
                }
                trace.emit(record, trace.failure(record.step, record.failure), 0L);
                runStore.saveSystem(record);
            });
        } catch (RuntimeException ignored) {
            // The caller is already reporting a failure; failing to note it must not replace that.
        }
    }

    public RunRecord cancelRun(String runId, String userId) {
        RunRecord existing = getRun(runId, userId);
        if (isFinished(existing)) {
            return existing;
        }
        ActiveRun active = activeRuns.get(runId);
        if (active != null) {
            // Stop the work first, then persist cancellation using the active worker's fencing token
            // so the HTTP thread never passes epoch=0 to Postgres.
            runStore.requestCancel(runId, clock.millis());
            active.cancel();
            return recordCancellation(existing, active.fencingToken);
        }
        try (RunStore.RunLock lock = runStore.acquireLock(runId)) {
            RunRecord reloaded = getRun(runId, userId);
            if (isFinished(reloaded)) {
                return reloaded;
            }
            // No thread is running this one, so nothing else will report it as finished.
            HarnessMetrics.runFinished(HarnessMetrics.OUTCOME_CANCELLED, java.time.Duration.ofMillis(
                    Math.max(0L, clock.millis() - (reloaded.startedAt > 0L ? reloaded.startedAt : reloaded.admittedAt))));
            return recordCancellation(reloaded, lock.fencingToken());
        } catch (LeaseConflictException remoteHeld) {
            // Another live instance holds the lease: record durable cancel request and notify it
            // via the event bus so the lease owner aborts and writes CANCELLED with its valid token.
            runStore.requestCancel(runId, clock.millis());
            eventBus.publishCancel(runId);
            return existing;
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
    /**
     * How long the run held a slot, by outcome. Called from the four places a run can end: the loop
     * finishing, the loop failing, the loop noticing a cancel, and a cancel of a run that no thread
     * is working on. A cancel that the loop also notices is counted once, by the loop.
     */
    private void recordFinish(String outcome, RunRecord record) {
        long startedAt = record.startedAt > 0L ? record.startedAt : record.admittedAt;
        HarnessMetrics.runFinished(outcome, java.time.Duration.ofMillis(Math.max(0L, record.endedAt - startedAt)));
    }

    private RunRecord recordCancellation(RunRecord record, long fencingToken) {
        record.status = RunStatus.CANCELLED;
        record.error = "Run cancelled by user";
        record.endedAt = clock.millis();
        releaseSandbox(record);
        checkpointWorkspace(record, fencingToken);
        trace.emit(record, trace.error(record.step + 1, "run cancelled", record.error), fencingToken);
        trace.save(record, fencingToken);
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

    public RunStore.ReplaySlice getRunReplay(String runId, Long afterCursor, String userId) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }
        RunStore.ReplaySlice slice = runStore.loadReplay(runId, afterCursor)
                .orElseThrow(() -> new NoSuchElementException("Run not found: " + runId));
        if (userId != null && !userId.equals(slice.record().userId)) {
            throw new SecurityException("Forbidden: run belongs to another user");
        }
        return slice;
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
        try (RunAdmission.Permit ignored = admission.acquire(userId, runId)) {
            return runStart(runId, prompt, userId, conversationId);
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

        HarnessMetrics.runStarted();
        HarnessMetrics.admissionWait(java.time.Duration.ofMillis(Math.max(0L, queuedMs)));

        try (RunStore.RunLock lock = runStore.acquireLock(runId)) {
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
            trace.save(record, lock.fencingToken());
            if (conversationId != null && !conversationId.isBlank()) {
                hydrateWorkspace(record);
            }
            return continueRun(record, false, lock);
        }
    }

    public RunResult resume(String runId) throws Exception {
        return resume(runId, false);
    }

    public RunResult resume(String runId, boolean retryRunning) throws Exception {
        return resume(runId, retryRunning, null);
    }

    public RunResult resume(String runId, boolean retryRunning, String userId) throws Exception {
        try (RunAdmission.Permit ignored = admission.acquire(userId, runId)) {
            return runResume(runId, retryRunning, userId);
        }
    }

    private RunResult runResume(String runId, boolean retryRunning, String userId) throws Exception {
        return runResume(runId, retryRunning, userId, 0L);
    }

    private RunResult runResume(String runId, boolean retryRunning, String userId, long queuedMs) throws Exception {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be blank");
        }

        HarnessMetrics.admissionWait(java.time.Duration.ofMillis(Math.max(0L, queuedMs)));

        try (RunStore.RunLock lock = runStore.acquireLock(runId)) {
            RunRecord record = runStore.load(runId)
                    .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));

            if (userId != null && !userId.equals(record.userId)) {
                throw new SecurityException("Forbidden: run belongs to another user");
            }

            if (record.status == RunStatus.COMPLETED) {
                return new RunResult(record.runId, record.finalResponse);
            }

            runStore.clearCancelRequest(runId, lock.fencingToken());
            hydrateWorkspace(record);
            return continueRun(record, retryRunning, lock);
        }
    }

    /**
     * One trace per run. The run span is the root, every model call, tool call, sandbox start and
     * workspace operation below it is a child, so a run's whole timeline is one trace that can be
     * opened from its run id.
     */
    private RunResult continueRun(RunRecord record, boolean retryRunning, RunStore.RunLock lock) throws Exception {
        Span runSpan = Telemetry.runSpan(record, provider.modelName());
        try (Scope ignored = runSpan.makeCurrent()) {
            return continueRunSteps(record, retryRunning, lock);
        } catch (Exception e) {
            Telemetry.markError(runSpan, e);
            throw e;
        } finally {
            Telemetry.finishRun(runSpan, record, provider.modelName());
        }
    }

    private RunResult continueRunSteps(RunRecord record, boolean retryRunning, RunStore.RunLock lock) throws Exception {
        if (record.events == null) {
            record.events = new ArrayList<>();
        }
        record.error = null;
        record.endedAt = null;
        if (record.startedAt == 0L) {
            record.startedAt = clock.millis();
        }
        long fencingToken = lock != null ? lock.fencingToken() : 0L;
        ActiveRun active = new ActiveRun(fencingToken);
        activeRuns.put(record.runId, active);
        if (lock != null) {
            lock.onLeaseLost(active::fenceOut);
        }
        AutoCloseable cancelSub = eventBus.subscribeCancel(record.runId, active::cancel);
        long deadlineMs = clock.millis() + runWallClock.toMillis();
        java.util.function.BiConsumer<String, String> deltaSink = streamModelOutput
                ? (kind, text) -> {
                    // The first delta of the run is the provider's own latency: the gap from the
                    // request to the first token, with none of this harness's work in it.
                    if (record.firstModelTokenAt == 0L) {
                        record.firstModelTokenAt = clock.millis();
                    }
                    eventBus.publishDelta(record.runId, kind, text);
                }
                : null;
        try {
            while (record.step < maxToolSteps) {
                if (active.fenced.get()) {
                    throw new FencedRunException("Run lease lost before step: " + record.runId);
                }
                if (active.cancelled.get() || runStore.isCancelRequested(record.runId)) {
                    return failCancelled(record, fencingToken, active);
                }
                checkWallClock(deadlineMs);

                ArrayNode pendingOutputs = null;
                if (record.currentToolCalls != null && !record.currentToolCalls.isEmpty()) {
                    pendingOutputs = executeAndCheckpointToolCalls(record, retryRunning, active, deadlineMs);
                }

                if (active.fenced.get()) {
                    throw new FencedRunException("Run lease lost during tools: " + record.runId);
                }
                if (active.cancelled.get() || runStore.isCancelRequested(record.runId)) {
                    return failCancelled(record, fencingToken, active);
                }
                checkWallClock(deadlineMs);

                int stepNumber = record.step + 1;
                trace.emit(record, trace.step(stepNumber), fencingToken);

                String reqMeta = provider.modelName();
                JsonNode seedInput = null;
                JsonNode toolOutputs = null;
                if (record.lastResponseId == null) {
                    seedInput = seedInputFor(record);
                } else {
                    toolOutputs = pendingOutputs;
                    reqMeta = "previous_response_id " + record.lastResponseId;
                }
                ModelRequest modelRequest = new ModelRequest(
                        INSTRUCTIONS,
                        toolRegistry.isEmpty() ? null : toolRegistry.toToolsJson(mapper),
                        seedInput,
                        record.lastResponseId,
                        toolOutputs,
                        new ModelRequest.Deadline(deadlineMs, runWallClock.toSeconds(), clock::millis),
                        deltaSink
                );

                long reqStart = clock.millis();
                if (record.firstModelCallAt == 0L) {
                    record.firstModelCallAt = reqStart;
                }
                ModelReply reply = callModel(modelRequest);
                trace.clearPartial(record.runId);
                long reqLatencyMs = Math.max(0L, clock.millis() - reqStart);

                if (active.fenced.get()) {
                    throw new FencedRunException("Run lease lost during model call: " + record.runId);
                }
                if (active.cancelled.get() || runStore.isCancelRequested(record.runId)) {
                    return failCancelled(record, fencingToken, active);
                }

                Integer tokensIn = reply.inputTokens();
                Integer tokensOut = reply.outputTokens();
                if (tokensIn != null) {
                    record.totalTokens += tokensIn;
                }
                if (tokensOut != null) {
                    record.totalTokens += tokensOut;
                }
                trace.emit(record, trace.request(stepNumber, reqMeta, reqLatencyMs, tokensIn, tokensOut), fencingToken);

                List<ToolCall> nextCalls = reply.toolCalls();

                if (nextCalls.isEmpty()) {
                    record.finalResponse = outputTextOrFail(reply.outputText());
                    record.currentToolCalls = new ArrayList<>();
                    trace.emit(record, trace.message(stepNumber), fencingToken);
                    record.status = RunStatus.COMPLETED;
                    record.endedAt = clock.millis();
                    recordFinish(HarnessMetrics.OUTCOME_COMPLETED, record);
                    releaseSandbox(record);
                    checkpointWorkspace(record, fencingToken);
                    trace.save(record, fencingToken);
                    recordTurnOutcome(record);
                    return new RunResult(record.runId, record.finalResponse);
                }

                record.lastResponseId = reply.responseId();
                record.currentToolCalls = nextCalls;
                for (ToolCall tc : nextCalls) {
                    trace.emit(record, trace.tool(tc, null), fencingToken);
                }
                record.step++;
                record.status = RunStatus.RUNNING;
                trace.save(record, fencingToken);
            }

            throw new RuntimeException("Exceeded max tool call steps (" + maxToolSteps + ")");
        } catch (FencedRunException fencedEx) {
            releaseSandbox(record);
            throw fencedEx;
        } catch (CancellationException cancelledEx) {
            throw cancelledEx;
        } catch (Exception e) {
            if (active.fenced.get()) {
                releaseSandbox(record);
                throw new FencedRunException("Run lease lost (fenced) for run: " + record.runId);
            }
            if (active.cancelled.get()) {
                return failCancelled(record, fencingToken, active);
            }
            record.status = RunStatus.FAILED;
            record.error = e.getMessage();
            record.failure = Failures.of(e, null, record.step + 1, clock.millis());
            record.endedAt = clock.millis();
            recordFinish(HarnessMetrics.OUTCOME_FAILED, record);
            releaseSandbox(record);
            checkpointWorkspaceQuietly(record, fencingToken);
            trace.emit(record, trace.failure(record.step + 1, record.failure), fencingToken);
            trace.save(record, fencingToken);
            recordTurnOutcome(record);
            throw e;
        } finally {
            try {
                cancelSub.close();
            } catch (Exception ignored) {
            }
            trace.clearPartial(record.runId);
            activeRuns.remove(record.runId, active);
        }
    }

    /**
     * One model call as a span. The step's slowest bar is usually here, so the span carries the
     * model and what the reply spent in tokens: a run's model wait can then be read off the trace
     * rather than inferred from the gap between two events.
     */
    private ModelReply callModel(ModelRequest request) throws Exception {
        Span span = Telemetry.start("model.call", Span.current());
        span.setAttribute(Telemetry.MODEL, provider.modelName() == null ? "unknown" : provider.modelName());
        try {
            ModelReply reply = provider.call(request);
            if (reply.inputTokens() != null) {
                span.setAttribute(Telemetry.TOKENS_IN, reply.inputTokens().longValue());
            }
            if (reply.outputTokens() != null) {
                span.setAttribute(Telemetry.TOKENS_OUT, reply.outputTokens().longValue());
            }
            return reply;
        } catch (Exception e) {
            Telemetry.markError(span, e);
            throw e;
        } finally {
            span.end();
        }
    }

    private void checkWallClock(long deadlineMs) {
        if (clock.millis() >= deadlineMs) {
            throw new RuntimeException("Run exceeded wall-clock limit (" + runWallClock.toSeconds() + "s)");
        }
    }

    private RunResult failCancelled(RunRecord record, long fencingToken) {
        return failCancelled(record, fencingToken, null);
    }

    /**
     * Ends a run that was stopped from outside the loop. A run the user cancelled says so; a run this
     * process stopped because it is shutting down says INTERRUPTED instead, which is what tells a
     * reader the work can be resumed rather than that someone changed their mind.
     */
    private RunResult failCancelled(RunRecord record, long fencingToken, ActiveRun active) {
        boolean interrupted = active != null && active.interrupted.get();
        String reason = interrupted
                ? "The harness stopped while this run was in progress; resume with retry_running=true to continue it"
                : "Run cancelled by user";
        releaseSandbox(record);
        checkpointWorkspaceQuietly(record, fencingToken);
        trace.emit(record, trace.error(record.step + 1, interrupted ? "run interrupted" : "run cancelled", reason),
                fencingToken);
        record.status = interrupted ? RunStatus.INTERRUPTED : RunStatus.CANCELLED;
        record.error = reason;
        record.endedAt = clock.millis();
        recordFinish(interrupted ? HarnessMetrics.OUTCOME_INTERRUPTED : HarnessMetrics.OUTCOME_CANCELLED, record);
        trace.save(record, fencingToken);
        recordTurnOutcome(record);
        throw new CancellationException(reason);
    }

    /**
     * Stops every run this process is working on, because the process is going away.
     *
     * <p>The work stops the way a cancel stops it, but each record is written INTERRUPTED and keeps
     * its tool-call state, so the run can be resumed on another instance instead of looking like the
     * user cancelled it. Returns how many runs were told to stop.
     */
    public int interruptActiveRuns(String reason) {
        String detail = reason == null || reason.isBlank() ? "the harness is shutting down" : reason.trim();
        int interrupted = 0;
        for (ActiveRun active : activeRuns.values()) {
            active.interrupted.set(true);
            active.cancel();
            interrupted++;
        }
        if (interrupted > 0) {
            System.out.println("Interrupting " + interrupted + " in-flight run(s): " + detail);
        }
        return interrupted;
    }

    /**
     * The one rule about a tool call a previous process left RUNNING: it is not run again unless the
     * caller asked for that, because some commands are safe to run twice and some of them are rm -rf.
     */
    static void requireRetryForRunningTool(ToolCall call, boolean retryRunning) {
        if (call.status() == ToolCallStatus.RUNNING && !retryRunning) {
            throw new IllegalStateException(
                    "Tool call '" + call.name() + "' (" + call.callId()
                            + ") was interrupted while RUNNING; resume with retry_running=true to re-execute"
            );
        }
    }

    /**
     * Whether this run may be resumed as asked. The loop asks the same question again when it gets to
     * the call, because a record can change between the answer and the work; this exists so a caller
     * can refuse the request before a run slot is taken, and so the wording is written once.
     */
    public static void checkResumable(RunRecord record, boolean retryRunning) {
        if (record == null || record.currentToolCalls == null) {
            return;
        }
        for (ToolCall call : record.currentToolCalls) {
            requireRetryForRunningTool(call, retryRunning);
        }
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
                requireRetryForRunningTool(call, retryRunning);

                ToolCall running = new ToolCall(
                        call.callId(),
                        call.name(),
                        call.arguments(),
                        ToolCallStatus.RUNNING,
                        call.output()
                );
                record.currentToolCalls.set(i, running);
                trace.save(record, active.fencingToken);
                trace.emit(record, trace.tool(running, null), active.fencingToken);

                long toolStart = clock.millis();
                if (record.firstToolCallAt == 0L) {
                    record.firstToolCallAt = toolStart;
                }
                boolean toolFailed = false;
                ToolOutcome outcome;
                Span toolSpan = Telemetry.start("tool.call", Span.current());
                toolSpan.setAttribute(Telemetry.TOOL_NAME, call.name() == null ? "" : call.name());
                if (call.callId() != null) {
                    toolSpan.setAttribute(Telemetry.TOOL_CALL_ID, call.callId());
                }
                try (Scope ignored = toolSpan.makeCurrent()) {
                    outcome = runTool(record, call.callId(), call.name(), call.arguments(), active);
                    toolFailed = outcome.failed();
                } catch (RuntimeException | Error e) {
                    Telemetry.markError(toolSpan, e);
                    throw e;
                } finally {
                    toolSpan.setAttribute(Telemetry.TOOL_FAILED, toolFailed);
                    toolSpan.end();
                }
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
                trace.emit(record, trace.tool(finished, toolLatencyMs), active.fencingToken);
                trace.save(record, active.fencingToken);
                if (active.fenced.get()) {
                    throw new FencedRunException("Run lease lost after tool execution: " + record.runId);
                }
                if (active.cancelled.get()) {
                    checkpointWorkspaceQuietly(record, active.fencingToken);
                    return outputs;
                }
            }

            ObjectNode outputItem = mapper.createObjectNode();
            outputItem.put("type", "function_call_output");
            outputItem.put("call_id", call.callId());
            outputItem.put("output", failed ? FAILED_TOOL_OUTPUT_PREFIX + result : result);
            outputs.add(outputItem);
        }
        // The workspace is checkpointed when the turn ends, not after every tool batch: a snapshot is a
        // whole tarball, and a crash mid-turn keeps the local directory anyway, which hydrate respects.
        return outputs;
    }

    private ToolOutcome runTool(RunRecord record, String callId, String name, String rawArgs, ActiveRun active) {
        Tool tool = toolRegistry.get(name);
        if (tool == null) {
            return new ToolOutcome("Unknown tool: " + name, true);
        }
        TraceRecorder.StdoutBatcher stdoutBatcher = trace.stdoutBatcher(record, callId, active.fencingToken);
        try {
            JsonNode args = (rawArgs == null || rawArgs.isBlank())
                    ? mapper.createObjectNode()
                    : mapper.readTree(rawArgs);
            Path workspace = workspaceFor(record);
            Tool.Context context = new Tool.Context(
                    record.runId,
                    workspace,
                    new Tool.Execution(
                            stdoutBatcher::append,
                            hook -> active.cancelHook.set(hook),
                            active.cancelled::get,
                            containerRef -> {
                                if (record.sandboxReadyAt == 0L) {
                                    record.sandboxReadyAt = clock.millis();
                                }
                            },
                            waitedMs -> record.sandboxWaitMs += waitedMs,
                            phases -> trace.emit(record, trace.sandboxPhases(phases), active.fencingToken)
                    )
            );
            String output = tool.handler().apply(context, args);
            return new ToolOutcome(output == null ? "" : output, tool.isFailure(output));
        } catch (FencedRunException fencedEx) {
            throw fencedEx;
        } catch (Exception e) {
            return new ToolOutcome("Tool error: " + e.getMessage(), true);
        } finally {
            active.cancelHook.set(null);
            if (!active.fenced.get()) {
                try {
                    stdoutBatcher.flush();
                } catch (FencedRunException ignored) {
                }
            }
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
    private JsonNode seedInputFor(RunRecord record) {
        if (record.conversationId == null || record.turnId == null) {
            return mapper.getNodeFactory().textNode(record.prompt);
        }
        List<Turn> prior;
        try {
            prior = conversations.priorTurns(record.conversationId, record.turnId);
        } catch (RuntimeException e) {
            System.err.println("Could not read the history of conversation " + record.conversationId
                    + ": " + e.getMessage());
            return mapper.getNodeFactory().textNode(record.prompt);
        }
        if (prior.isEmpty()) {
            return mapper.getNodeFactory().textNode(record.prompt);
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
        return items;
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

    /** A reply with no tool calls has to carry text; anything else is a failed run, not an empty one. */
    private static String outputTextOrFail(String text) {
        if (text == null) {
            throw new RuntimeException("No text returned by OpenAI");
        }
        return text;
    }

    /**
     * Releases any cached ephemeral sandbox executor once the run reaches a terminal state.
     * The durable workspace directory on the host volume stays intact for future resume.
     */
    private void hydrateWorkspace(RunRecord record) {
        if (workspaceSnapshots == null) {
            return;
        }
        Span span = Telemetry.start("workspace.hydrate", Span.current());
        span.setAttribute(Telemetry.WORKSPACE_SCOPE, workspaceScope(record));
        try {
            workspaceSnapshots.hydrate(WorkspaceSnapshotStore.Scope.forRun(record), workspaceFor(record));
        } catch (RuntimeException e) {
            Telemetry.markError(span, e);
            throw e;
        } finally {
            span.end();
        }
    }

    private void checkpointWorkspace(RunRecord record, long fencingToken) {
        if (workspaceSnapshots == null) {
            return;
        }
        Span span = Telemetry.start("workspace.checkpoint", Span.current());
        span.setAttribute(Telemetry.WORKSPACE_SCOPE, workspaceScope(record));
        try {
            workspaceSnapshots.checkpoint(WorkspaceSnapshotStore.Scope.forRun(record), workspaceFor(record), fencingToken);
        } catch (RuntimeException e) {
            Telemetry.markError(span, e);
            throw e;
        } finally {
            span.end();
        }
    }

    private static String workspaceScope(RunRecord record) {
        return record.conversationId == null || record.conversationId.isBlank() ? "run" : "conversation";
    }

    private void checkpointWorkspaceQuietly(RunRecord record, long fencingToken) {
        try {
            checkpointWorkspace(record, fencingToken);
        } catch (FencedRunException fenced) {
            throw fenced;
        } catch (RuntimeException e) {
            System.err.println("Workspace checkpoint failed for run " + record.runId + ": " + e.getMessage());
        }
    }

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
            public ExecutionResult execute(SandboxExecutor.Request request) {
                throw new UnsupportedOperationException(
                        "no sandbox executor is configured for this service, so run_command cannot run: "
                                + request.command());
            }

            @Override
            public void release(String runId) {}

            @Override
            public int sweepOrphans(Set<String> liveRunIds) {
                return 0;
            }
        };
    }
}

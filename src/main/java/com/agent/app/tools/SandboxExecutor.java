package com.agent.app.tools;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * Ephemeral command execution backend for {@code run_command}.
 *
 * Implementations treat containers/pods as a disposable compute cache mounted onto the run's durable
 * workspace volume. Swapping local Docker for Kubernetes Jobs/Pods + PVCs requires replacing only
 * this interface implementation.
 */
public interface SandboxExecutor extends AutoCloseable {

    record ExecutionResult(int exitCode, String output, boolean timedOut, boolean cancelled) {
        public ExecutionResult(int exitCode, String output, boolean timedOut) {
            this(exitCode, output, timedOut, false);
        }
    }

    interface CancelControl {
        CancelControl NONE = new CancelControl() {
            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public void onCancel(Runnable hook) {}
        };

        boolean isCancelled();

        void onCancel(Runnable hook);
    }

    /**
     * One command and everything a caller may want to hear about it.
     *
     * This is a request object rather than six parameters for a reason: an overload chain lets an
     * implementation override the short form and silently drop streaming, cancellation or the slot
     * wait, and nothing says so. Here a backend that cannot stream simply never reads that field, and
     * a caller that does not care passes {@link #of}.
     */
    record Request(
            String runId,
            Path workspace,
            String command,
            Duration timeout,
            Consumer<String> onOutputChunk,
            CancelControl cancelControl,
            Consumer<String> onSandboxReady,
            LongConsumer onSlotWait,
            /**
             * Called once per pod with a JSON object of epoch-millisecond timestamps for the phases of
             * its startup, so a run's startup window can be split instead of only totalled. A backend
             * that has nothing to report simply never reads it.
             */
            Consumer<String> onSandboxPhases
    ) {
        public Request {
            onOutputChunk = onOutputChunk != null ? onOutputChunk : chunk -> {};
            cancelControl = cancelControl != null ? cancelControl : CancelControl.NONE;
            onSandboxReady = onSandboxReady != null ? onSandboxReady : ref -> {};
            onSlotWait = onSlotWait != null ? onSlotWait : waitedMs -> {};
            onSandboxPhases = onSandboxPhases != null ? onSandboxPhases : phases -> {};
        }

        /** A request that wants only the answer: no streaming, no cancel, no timing. */
        public static Request of(String runId, Path workspace, String command, Duration timeout) {
            return new Request(runId, workspace, command, timeout, null, null, null, null, null);
        }
    }

    ExecutionResult execute(Request request) throws IOException, InterruptedException;

    void release(String runId);

    int sweepOrphans(Set<String> liveRunIds);

    @Override
    default void close() {}
}

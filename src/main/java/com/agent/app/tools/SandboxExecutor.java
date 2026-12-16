package com.agent.app.tools;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.function.Consumer;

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

    ExecutionResult execute(String runId, Path workspace, String command, Duration timeout)
            throws IOException, InterruptedException;

    default ExecutionResult execute(
            String runId,
            Path workspace,
            String command,
            Duration timeout,
            Consumer<String> onOutputChunk,
            CancelControl cancelControl
    ) throws IOException, InterruptedException {
        return execute(runId, workspace, command, timeout);
    }

    /**
     * The same command as {@link #execute(String, Path, String, Duration, Consumer, CancelControl)}, and
     * also hands back the container once it is confirmed running and ready for the command. An executor
     * that cannot tell keeps the default, which never calls the listener.
     */
    default ExecutionResult execute(
            String runId,
            Path workspace,
            String command,
            Duration timeout,
            Consumer<String> onOutputChunk,
            CancelControl cancelControl,
            Consumer<String> onSandboxReady
    ) throws IOException, InterruptedException {
        return execute(runId, workspace, command, timeout, onOutputChunk, cancelControl);
    }

    /**
     * The same command as the seven-argument form, and also reports how long the run waited for a
     * container slot before it could start, when the executor limits live containers. Never called
     * when the run did not wait.
     */
    default ExecutionResult execute(
            String runId,
            Path workspace,
            String command,
            Duration timeout,
            Consumer<String> onOutputChunk,
            CancelControl cancelControl,
            Consumer<String> onSandboxReady,
            java.util.function.LongConsumer onSlotWait
    ) throws IOException, InterruptedException {
        return execute(runId, workspace, command, timeout, onOutputChunk, cancelControl, onSandboxReady);
    }

    void release(String runId);

    int sweepOrphans(Set<String> liveRunIds);

    @Override
    default void close() {}
}

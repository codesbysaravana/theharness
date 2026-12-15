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

    void release(String runId);

    int sweepOrphans(Set<String> liveRunIds);

    @Override
    default void close() {}
}

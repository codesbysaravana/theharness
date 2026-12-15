package com.agent.app.tools;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;

/**
 * Ephemeral command execution backend for {@code run_command}.
 *
 * Implementations treat containers/pods as a disposable compute cache mounted onto the run's durable
 * workspace volume. Swapping local Docker for Kubernetes Jobs/Pods + PVCs requires replacing only
 * this interface implementation.
 */
public interface SandboxExecutor extends AutoCloseable {

    record ExecutionResult(int exitCode, String output, boolean timedOut) {}

    ExecutionResult execute(String runId, Path workspace, String command, Duration timeout)
            throws IOException, InterruptedException;

    void release(String runId);

    int sweepOrphans(Set<String> liveRunIds);

    @Override
    default void close() {}
}

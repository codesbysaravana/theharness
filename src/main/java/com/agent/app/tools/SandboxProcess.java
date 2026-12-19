package com.agent.app.tools;

import com.agent.app.tools.SandboxExecutor.ExecutionResult;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * One child process, run with a watchdog, streamed output and a kill hook.
 *
 * <p>Both sandbox backends drive a command-line client ({@code docker}, {@code kubectl}) and both
 * need the same four things from it: chunks as they arrive, a cap on what is kept, a timeout, and a
 * cancel that stops the command rather than only the client. Keeping that in one place is what makes
 * a backend a matter of which commands are built, not how a process is read.
 */
final class SandboxProcess {

    static final int MAX_OUTPUT_CHARS = 16_384;

    private SandboxProcess() {
    }

    static ExecutionResult run(
            List<String> command,
            Duration timeout,
            Consumer<String> onOutputChunk,
            Runnable onKill,
            BooleanSupplier isCancelled
    ) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .start();

        AtomicBoolean timedOut = new AtomicBoolean(false);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean done = new AtomicBoolean(false);

        Thread watchdog = Thread.ofVirtual().start(() -> {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (!done.get()) {
                if (isCancelled.getAsBoolean()) {
                    cancelled.set(true);
                    killProcessTree(process, onKill);
                    return;
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0L) {
                    timedOut.set(true);
                    killProcessTree(process, onKill);
                    return;
                }
                try {
                    if (process.waitFor(Math.min(50L, remainingMs), TimeUnit.MILLISECONDS)) {
                        return;
                    }
                } catch (InterruptedException ignored) {
                    return;
                }
            }
        });

        StringBuilder buffer = new StringBuilder();
        boolean truncated = false;
        try (var reader = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
            char[] chunk = new char[1024];
            int read;
            while ((read = reader.read(chunk)) != -1) {
                String text = new String(chunk, 0, read);
                onOutputChunk.accept(text);
                int remaining = MAX_OUTPUT_CHARS - buffer.length();
                if (remaining > 0) {
                    int toWrite = Math.min(read, remaining);
                    buffer.append(chunk, 0, toWrite);
                    if (toWrite < read) {
                        truncated = true;
                    }
                } else {
                    truncated = true;
                }
            }
        } finally {
            done.set(true);
            watchdog.interrupt();
        }

        int exitCode = process.waitFor();
        String output = truncated ? buffer + "\n...[truncated]" : buffer.toString();
        if (cancelled.get() || isCancelled.getAsBoolean()) {
            return new ExecutionResult(-1, output, false, true);
        }
        if (timedOut.get()) {
            return new ExecutionResult(-1, output, true, false);
        }
        return new ExecutionResult(exitCode, output, false, false);
    }

    private static void killProcessTree(Process process, Runnable onKill) {
        if (onKill != null) {
            try {
                onKill.run();
            } catch (RuntimeException ignored) {
            }
        }
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }
}

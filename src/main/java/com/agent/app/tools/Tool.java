package com.agent.app.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * One thing the model can do, plus the rule that says when its own output means the call failed.
 * Every tool already words a failure one way or another; the predicate is where the tool states which
 * way, so the run record and the model both see a failure as a failure instead of another result.
 */
public record Tool(
        String name,
        String description,
        ObjectNode parameters,
        BiFunction<Context, JsonNode, String> handler,
        Predicate<String> failure
) {

    /**
     * The default: most tools open a failure with {@code Error:}. A tool whose output has a different
     * shape, like {@code run_command} and its exit code, passes its own predicate instead.
     */
    static final Predicate<String> DEFAULT_FAILURE = output ->
            output != null && (output.startsWith("Error:") || output.startsWith("Tool error: "));

    public Tool {
        failure = failure != null ? failure : DEFAULT_FAILURE;
    }

    public Tool(
            String name,
            String description,
            ObjectNode parameters,
            BiFunction<Context, JsonNode, String> handler
    ) {
        this(name, description, parameters, handler, DEFAULT_FAILURE);
    }

    public Tool(
            String name,
            String description,
            ObjectNode parameters,
            Function<JsonNode, String> handler
    ) {
        this(name, description, parameters, (ctx, args) -> handler.apply(args), DEFAULT_FAILURE);
    }

    /** Whether this tool's own output says the call failed. */
    public boolean isFailure(String output) {
        return failure.test(output);
    }

    public record Context(
            String runId,
            Path workspace,
            Consumer<String> onOutputChunk,
            Consumer<Runnable> onCancelHook,
            BooleanSupplier isCancelled,
            /**
             * Called with the container reference once the sandbox is confirmed running and ready for
             * this command, which is the moment a run's startup window closes.
             */
            Consumer<String> onSandboxReady,
            /**
             * Called with the milliseconds a run spent waiting for a free container slot, so the
             * wait shows on the run instead of having to be inferred. Not called when it did not wait.
             */
            java.util.function.LongConsumer onSlotWait
    ) {
        public Context(String runId) {
            this(runId, null, chunk -> {}, hook -> {}, () -> false, ref -> {}, ms -> {});
        }

        public Context(String runId, Path workspace) {
            this(runId, workspace, chunk -> {}, hook -> {}, () -> false, ref -> {}, ms -> {});
        }

        public Context(
                String runId,
                Path workspace,
                Consumer<String> onOutputChunk,
                Consumer<Runnable> onCancelHook,
                BooleanSupplier isCancelled,
                Consumer<String> onSandboxReady
        ) {
            this(runId, workspace, onOutputChunk, onCancelHook, isCancelled, onSandboxReady, ms -> {});
        }

        /** For a tool that does not care when the sandbox became ready. */
        public Context(
                String runId,
                Path workspace,
                Consumer<String> onOutputChunk,
                Consumer<Runnable> onCancelHook,
                BooleanSupplier isCancelled
        ) {
            this(runId, workspace, onOutputChunk, onCancelHook, isCancelled, ref -> {}, ms -> {});
        }
    }
}

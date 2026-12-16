package com.agent.app.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

public record Tool(
        String name,
        String description,
        ObjectNode parameters,
        BiFunction<Context, JsonNode, String> handler
) {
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
            Consumer<String> onSandboxReady
    ) {
        public Context(String runId) {
            this(runId, null, chunk -> {}, hook -> {}, () -> false, ref -> {});
        }

        public Context(String runId, Path workspace) {
            this(runId, workspace, chunk -> {}, hook -> {}, () -> false, ref -> {});
        }

        /** For a tool that does not care when the sandbox became ready. */
        public Context(
                String runId,
                Path workspace,
                Consumer<String> onOutputChunk,
                Consumer<Runnable> onCancelHook,
                BooleanSupplier isCancelled
        ) {
            this(runId, workspace, onOutputChunk, onCancelHook, isCancelled, ref -> {});
        }
    }

    public Tool(
            String name,
            String description,
            ObjectNode parameters,
            Function<JsonNode, String> handler
    ) {
        this(name, description, parameters, (ctx, args) -> handler.apply(args));
    }
}

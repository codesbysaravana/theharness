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
            BooleanSupplier isCancelled
    ) {
        public Context(String runId) {
            this(runId, null, chunk -> {}, hook -> {}, () -> false);
        }

        public Context(String runId, Path workspace) {
            this(runId, workspace, chunk -> {}, hook -> {}, () -> false);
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

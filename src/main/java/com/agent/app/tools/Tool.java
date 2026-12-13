package com.agent.app.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.function.BiFunction;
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
            String containerId,
            Consumer<String> onContainerId
    ) {
        public Context(String runId) {
            this(runId, null, id -> {});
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

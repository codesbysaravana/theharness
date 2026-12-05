package com.agent.app.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.function.Function;

public record Tool(
        String name,
        String description,
        ObjectNode parameters,
        Function<JsonNode, String> handler
) {
}

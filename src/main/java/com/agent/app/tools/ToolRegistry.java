package com.agent.app.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class ToolRegistry {

    private final Map<String, Tool> tools = new ConcurrentHashMap<>();

    public void register(Tool tool) {
        tools.put(tool.name(), tool);
        System.out.println("Registered tool: " + tool.name());
    }

    public Tool get(String name) {
        return tools.get(name);
    }

    public boolean isEmpty() {
        return tools.isEmpty();
    }

    public ArrayNode toToolsJson(ObjectMapper mapper) {
        ArrayNode array = mapper.createArrayNode();
        for (Tool tool : tools.values()) {
            ObjectNode node = mapper.createObjectNode();
            node.put("type", "function");
            node.put("name", tool.name());
            node.put("description", tool.description());
            if (tool.parameters() != null) {
                node.set("parameters", tool.parameters());
            } else {
                ObjectNode empty = mapper.createObjectNode();
                empty.put("type", "object");
                empty.set("properties", mapper.createObjectNode());
                node.set("parameters", empty);
            }
            array.add(node);
        }
        return array;
    }
}

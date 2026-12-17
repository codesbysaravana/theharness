package com.agent.app.services;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * A provider that answers from a canned response object and hands back the request body the real
 * provider would have put on the wire, so a test can check what a run asked for without a network.
 */
public class CannedModelProvider extends OpenAiModelProvider {

    /** One canned answer, given the request body this provider built. */
    @FunctionalInterface
    public interface Reply {
        JsonNode to(ObjectNode body) throws Exception;
    }

    private final Reply reply;

    public CannedModelProvider(Reply reply) {
        this("test-model", null, reply);
    }

    public CannedModelProvider(String modelName, String reasoningEffort, Reply reply) {
        super(null, "test-key", modelName, reasoningEffort, millis -> {}, () -> 0.5);
        this.reply = reply;
    }

    @Override
    public ModelReply call(ModelRequest request) throws Exception {
        return ModelReply.fromResponse(reply.to(buildBody(request)));
    }
}

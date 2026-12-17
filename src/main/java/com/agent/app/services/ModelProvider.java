package com.agent.app.services;

/**
 * A model backend. The service drives the run and decides what to ask for; the provider owns
 * everything specific to how a model is called: the request body, the auth, the retries, the
 * stream and how a reply is read back. Swapping the implementation is how a load test takes the
 * real provider out of the picture without the service knowing.
 */
public interface ModelProvider {

    /** The model this provider calls, as it goes on the request and on the run's trace. */
    String modelName();

    /** Sends one turn's request and returns the reply, read. */
    ModelReply call(ModelRequest request) throws Exception;
}

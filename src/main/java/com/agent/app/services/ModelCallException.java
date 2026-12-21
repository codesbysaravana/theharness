package com.agent.app.services;

/**
 * A model call that failed for a reason worth telling the caller: the provider answered with an
 * error, the stream ended without a finished response, or the run's budget ran out mid-call.
 *
 * <p>It exists so those failures are not in the same bucket as a stack trace from inside the
 * harness. A {@code 500} says nothing about what happened and is answered with a fixed sentence; a
 * failure from the provider is answered with what the provider said, because that is the only way
 * the person waiting learns whether to retry, wait, or fix their key.
 */
public class ModelCallException extends RuntimeException {

    public ModelCallException(String message) {
        super(message);
    }

    public ModelCallException(String message, Throwable cause) {
        super(message, cause);
    }
}

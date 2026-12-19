package com.agent.app.runs;

/**
 * Thrown when a worker's fencing token has been superseded by a newer lease epoch.
 * Maps to HTTP 409 Conflict and signals the stale worker to abort without writing further state.
 */
public class FencedRunException extends IllegalStateException {
    public FencedRunException(String message) {
        super(message);
    }
}

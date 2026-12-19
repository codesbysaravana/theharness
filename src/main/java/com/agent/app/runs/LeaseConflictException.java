package com.agent.app.runs;

/**
 * Thrown when another live worker currently holds the exclusive lease for a run.
 * Maps to HTTP 409 Conflict.
 */
public class LeaseConflictException extends IllegalStateException {
    public LeaseConflictException(String message) {
        super(message);
    }
}

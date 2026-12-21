package com.agent.app.runs;

import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * Turning a thrown exception into something a run can keep.
 *
 * A run that dies used to leave one sentence in {@code error} and the rest in the process log, where
 * it was gone as soon as the pod restarted. This keeps the class, the message and the frames on the
 * record itself, so the API can hand them back to the owner of the run and a page can show them.
 */
public final class Failures {

    /** A stack trace is evidence, not a payload: this is the most of one a run record carries. */
    public static final int MAX_STACK_TRACE_CHARS = 65_536;

    private Failures() {}

    /**
     * The failure for a throwable, or null for a null throwable (a run can end without one).
     *
     * @param kind which boundary was being crossed when it was thrown, e.g. {@code model} or
     *             {@code sandbox}; {@link #kindOf(Throwable)} guesses from the class when a caller
     *             has nothing better
     */
    public static RunRecord.Failure of(Throwable thrown, String kind, Integer step, long at) {
        if (thrown == null) {
            return null;
        }
        return new RunRecord.Failure(
                at,
                kind != null && !kind.isBlank() ? kind : kindOf(thrown),
                thrown.getClass().getName(),
                thrown.getMessage(),
                stackTrace(thrown),
                step
        );
    }

    /** The formatted stack trace, causes and suppressed exceptions included, capped in length. */
    public static String stackTrace(Throwable thrown) {
        if (thrown == null) {
            return null;
        }
        StringWriter buffer = new StringWriter();
        try (PrintWriter writer = new PrintWriter(buffer)) {
            thrown.printStackTrace(writer);
        }
        String trace = buffer.toString();
        if (trace.length() <= MAX_STACK_TRACE_CHARS) {
            return trace;
        }
        return trace.substring(0, MAX_STACK_TRACE_CHARS)
                + "\n… truncated at " + MAX_STACK_TRACE_CHARS + " characters";
    }

    /**
     * Which boundary a throwable came from, by its class. The callers that know better pass their own
     * kind; this is the fallback for the ones that do not, and it only ever has to be roughly right.
     */
    public static String kindOf(Throwable thrown) {
        if (thrown == null) {
            return "internal";
        }
        String name = thrown.getClass().getName();
        if (name.equals("com.agent.app.services.ModelCallException")) {
            return "model";
        }
        if (name.equals("com.agent.app.runs.FencedRunException")
                || name.equals("com.agent.app.runs.LeaseConflictException")) {
            return "lease";
        }
        if (name.equals("com.agent.app.services.RunAdmission$CapacityException")) {
            return "admission";
        }
        if (thrown instanceof java.util.concurrent.CancellationException) {
            return "cancel";
        }
        if (thrown instanceof SecurityException) {
            return "security";
        }
        if (thrown instanceof IllegalArgumentException) {
            return "request";
        }
        if (thrown instanceof java.io.IOException || thrown instanceof java.io.UncheckedIOException) {
            return "io";
        }
        if (thrown instanceof OutOfMemoryError) {
            return "memory";
        }
        return "internal";
    }
}

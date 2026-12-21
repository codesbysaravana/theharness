package com.agent.app.runs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The exception a run keeps, and how it is turned into something a page can show. */
class FailuresTest {

    @Test
    void keepsTheClassMessageAndFramesOfTheThrow() {
        IllegalStateException thrown = new IllegalStateException("the sandbox never came back");

        RunRecord.Failure failure = Failures.of(thrown, "sandbox", 3, 1_700_000_000_000L);

        assertEquals(1_700_000_000_000L, failure.at());
        assertEquals("sandbox", failure.kind());
        assertEquals("java.lang.IllegalStateException", failure.exception());
        assertEquals("the sandbox never came back", failure.message());
        assertEquals(3, failure.step());
        assertTrue(failure.stackTrace().startsWith("java.lang.IllegalStateException: the sandbox never came back"),
                "a stack trace starts with the throw");
        assertTrue(failure.stackTrace().contains("FailuresTest.keepsTheClassMessageAndFramesOfTheThrow"),
                "and carries the frame that threw it, with the class and the line");
    }

    @Test
    void keepsTheCauseChain() {
        RuntimeException thrown = new RuntimeException("run failed",
                new java.net.SocketTimeoutException("connect timed out"));

        String trace = Failures.of(thrown, null, 1, 0L).stackTrace();

        assertTrue(trace.contains("java.net.SocketTimeoutException: connect timed out"), trace);
        assertTrue(trace.contains("Caused by:"), "the cause is part of the evidence");
    }

    @Test
    void capsAnEnormousTraceInsteadOfStoringAllOfIt() {
        StringBuilder message = new StringBuilder();
        for (int i = 0; i < 400_000; i++) {
            message.append('x');
        }
        RuntimeException thrown = new RuntimeException(message.toString());

        RunRecord.Failure failure = Failures.of(thrown, null, 1, 0L);

        assertTrue(failure.stackTrace().length() < Failures.MAX_STACK_TRACE_CHARS + 200,
                "a stack trace on a run record is capped");
        assertTrue(failure.stackTrace().contains("truncated"), "and says that it was cut");
    }

    @Test
    void aThrowWithoutAMessageStillKeepsItsClass() {
        RunRecord.Failure failure = Failures.of(new NullPointerException(), null, 2, 0L);

        assertEquals("java.lang.NullPointerException", failure.exception());
        assertNull(failure.message());
        assertTrue(failure.stackTrace().contains("java.lang.NullPointerException"));
    }

    @Test
    void namesTheBoundaryItCameFrom() {
        assertEquals("model", Failures.kindOf(new com.agent.app.services.ModelCallException("429 from the model")));
        assertEquals("lease", Failures.kindOf(new FencedRunException("lease lost")));
        assertEquals("security", Failures.kindOf(new SecurityException("nope")));
        assertEquals("request", Failures.kindOf(new IllegalArgumentException("bad id")));
        assertEquals("io", Failures.kindOf(new java.io.IOException("connection reset")));
        assertEquals("internal", Failures.kindOf(new IllegalStateException("?")));
        assertEquals("memory", Failures.kindOf(new OutOfMemoryError("heap")));
    }

    @Test
    void noThrowableMeansNoFailure() {
        assertNull(Failures.of(null, "model", 1, 0L));
    }
}

package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

class LLMServiceTest {

    @Test
    void generateAsyncRunsOnVirtualThread() {
        AtomicBoolean ranOnVirtualThread = new AtomicBoolean(false);
        LLMService service = new LLMService(null, "test-key") {
            @Override
            public String generate(String prompt) {
                ranOnVirtualThread.set(Thread.currentThread().isVirtual());
                return "echo:" + prompt;
            }
        };

        String result = service.generateAsync("hello").join();

        assertTrue(ranOnVirtualThread.get());
        assertEquals("echo:hello", result);
    }

    @Test
    void generateAsyncWrapsFailuresInCompletionException() {
        LLMService service = new LLMService(null, "test-key") {
            @Override
            public String generate(String prompt) {
                throw new IllegalArgumentException("bad prompt");
            }
        };

        CompletionException ex = assertThrows(
                CompletionException.class,
                () -> service.generateAsync("").join()
        );
        assertTrue(ex.getCause() instanceof IllegalArgumentException);
    }
}

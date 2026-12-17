package com.agent.app.services;

/** How a provider waits between retries. A test hands in a list it can read afterwards. */
@FunctionalInterface
public interface BackoffSleeper {
    void sleep(long millis) throws InterruptedException;
}

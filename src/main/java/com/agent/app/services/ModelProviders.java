package com.agent.app.services;

import com.agent.app.config.Config;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** Which provider a service built without one talks to, decided by Config. */
public final class ModelProviders {

    private ModelProviders() {}

    public static ModelProvider fromConfig() {
        if (Config.isStubModelProvider()) {
            return new StubModelProvider(StubModelProvider.Settings.fromConfig(), Thread::sleep);
        }
        return new OpenAiModelProvider(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
                Config.getOpenAiApiKey()
        );
    }
}

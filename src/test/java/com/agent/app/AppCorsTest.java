package com.agent.app;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.cors.CorsHandler;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * The console is served from the same origin as the API, so nothing legitimate needs a cross-origin
 * answer. These pin down that a browser on another origin does not get one unless an operator asked
 * for that origin by name.
 */
class AppCorsTest {

    @Test
    void noOriginsConfiguredMeansNoCorsHandlerAtAll() {
        assertNull(App.createCorsHandler(List.of()));
        assertNull(App.createCorsHandler(null));
    }

    @Test
    void anotherOriginGetsNoCrossOriginPermission() {
        CorsHandler handler = App.createCorsHandler(List.of("https://console.example"));
        assertNotNull(handler);

        EmbeddedChannel channel = new EmbeddedChannel(handler);
        HttpResponse answer = preflight(channel, "https://evil.example");

        assertTrue(answer == null || answer.headers().get(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN) == null,
                "a browser on an unlisted origin is not told it may read the answer");
        channel.finish();
    }

    @Test
    void aConfiguredOriginIsAnswered() {
        CorsHandler handler = App.createCorsHandler(List.of("https://console.example"));

        EmbeddedChannel channel = new EmbeddedChannel(handler);
        HttpResponse answer = preflight(channel, "https://console.example");

        assertTrue(answer != null && answer.headers().contains(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN),
                "the operator's own console origin is allowed");
        channel.finish();
    }

    private HttpResponse preflight(EmbeddedChannel channel, String origin) {
        DefaultFullHttpRequest request = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.OPTIONS, "/runs");
        request.headers().set(HttpHeaderNames.ORIGIN, origin);
        request.headers().set(HttpHeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET");
        channel.writeInbound(request);
        Object written = channel.readOutbound();
        return written instanceof HttpResponse response ? response : null;
    }
}

package com.agent.app.router;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;

import org.junit.jupiter.api.Test;

class SecurityHeadersHandlerTest {

    @Test
    void everyResponseCarriesTheHeaders() {
        EmbeddedChannel channel = new EmbeddedChannel(new SecurityHeadersHandler());
        HttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);

        channel.writeOutbound(response);
        HttpResponse written = channel.readOutbound();

        assertEquals("nosniff", written.headers().get(SecurityHeadersHandler.X_CONTENT_TYPE_OPTIONS));
        assertEquals("DENY", written.headers().get(SecurityHeadersHandler.X_FRAME_OPTIONS));
        assertEquals("no-referrer", written.headers().get(SecurityHeadersHandler.REFERRER_POLICY));
        assertEquals("no-store", written.headers().get(HttpHeaderNames.CACHE_CONTROL));
        channel.finish();
    }

    @Test
    void anErrorResponseIsNoDifferent() {
        EmbeddedChannel channel = new EmbeddedChannel(new SecurityHeadersHandler());
        HttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.UNAUTHORIZED);

        channel.writeOutbound(response);
        HttpResponse written = channel.readOutbound();

        assertEquals("nosniff", written.headers().get(SecurityHeadersHandler.X_CONTENT_TYPE_OPTIONS));
        assertEquals("no-store", written.headers().get(HttpHeaderNames.CACHE_CONTROL));
        channel.finish();
    }

    @Test
    void aResponseThatChoseItsOwnCachePolicyKeepsIt() {
        EmbeddedChannel channel = new EmbeddedChannel(new SecurityHeadersHandler());
        DefaultFullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-cache");

        channel.writeOutbound(response);
        HttpResponse written = channel.readOutbound();

        assertEquals("no-cache", written.headers().get(HttpHeaderNames.CACHE_CONTROL),
                "an event stream's own policy is not overwritten");
        channel.finish();
    }

    @Test
    void aNonHttpMessageIsPassedThrough() {
        EmbeddedChannel channel = new EmbeddedChannel(new SecurityHeadersHandler());
        Object payload = new Object();

        channel.writeOutbound(payload);

        assertEquals(payload, channel.readOutbound());
        assertNull(channel.readOutbound());
        channel.finish();
    }
}

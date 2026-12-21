package com.agent.app.router;

import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponse;

/**
 * The response headers a browser needs from the API itself.
 *
 * <p>The nginx in front of the box adds these, but nothing guarantees the API is only ever reached
 * through that nginx: the pod's own port, a Service in a cluster and a direct call from a script all
 * skip it. So the answer carries them whatever answered it, including the 401s and the 404s that
 * never reach a handler.
 *
 * <p>{@code no-store} is set unless the response already chose a cache policy, because the
 * event-stream endpoint sets its own and a run's trace is not something a shared cache should keep.
 */
public final class SecurityHeadersHandler extends ChannelDuplexHandler {

    static final String X_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
    static final String X_FRAME_OPTIONS = "X-Frame-Options";
    static final String REFERRER_POLICY = "Referrer-Policy";

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (msg instanceof HttpResponse response) {
            var headers = response.headers();
            if (!headers.contains(X_CONTENT_TYPE_OPTIONS)) {
                headers.set(X_CONTENT_TYPE_OPTIONS, "nosniff");
            }
            if (!headers.contains(X_FRAME_OPTIONS)) {
                headers.set(X_FRAME_OPTIONS, "DENY");
            }
            if (!headers.contains(REFERRER_POLICY)) {
                headers.set(REFERRER_POLICY, "no-referrer");
            }
            if (!headers.contains(HttpHeaderNames.CACHE_CONTROL)) {
                headers.set(HttpHeaderNames.CACHE_CONTROL, "no-store");
            }
        }
        ctx.write(msg, promise);
    }
}

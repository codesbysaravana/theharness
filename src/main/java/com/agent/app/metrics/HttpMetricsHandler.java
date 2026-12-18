package com.agent.app.metrics;

import java.util.concurrent.TimeUnit;

import com.agent.app.router.Router;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.util.AttributeKey;

/**
 * Times every request and tags it with the route it matched and the status it was answered with.
 *
 * <p>The label is the route <em>template</em>, never the path as asked: {@code /runs/7f3a...} would
 * make a new time series per run id, which is how a metrics endpoint falls over. A request that
 * matched no route is {@code unmatched}, so 404s are counted without turning a random URL into a
 * label.
 *
 * <p>It sits in the pipeline rather than in each handler because an answer's status is only known
 * once it is written, and it records one observation per request: the first response head that goes
 * out. An event stream writes its head and then many chunks, and the request is done when the head is.
 */
public final class HttpMetricsHandler extends ChannelDuplexHandler {

    private static final AttributeKey<Long> STARTED_AT = AttributeKey.valueOf("theharness.metrics.startedAt");
    private static final AttributeKey<String> ROUTE = AttributeKey.valueOf("theharness.metrics.route");
    private static final AttributeKey<String> METHOD = AttributeKey.valueOf("theharness.metrics.method");
    private static final AttributeKey<Boolean> RECORDED = AttributeKey.valueOf("theharness.metrics.recorded");
    private static final String UNMATCHED = "unmatched";

    private final Router router;

    public HttpMetricsHandler(Router router) {
        this.router = router != null ? router : new Router();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg instanceof FullHttpRequest request) {
            try {
                ctx.channel().attr(STARTED_AT).set(System.nanoTime());
                ctx.channel().attr(ROUTE).set(routeOf(request));
                ctx.channel().attr(METHOD).set(request.method().name());
                ctx.channel().attr(RECORDED).set(Boolean.FALSE);
            } catch (RuntimeException ignored) {
                // A request that cannot be labelled is still a request; it must not fail because of it.
            }
        }
        super.channelRead(ctx, msg);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (msg instanceof HttpResponse response) {
            record(ctx, response);
        }
        super.write(ctx, msg, promise);
    }

    private void record(ChannelHandlerContext ctx, HttpResponse response) {
        try {
            if (Boolean.TRUE.equals(ctx.channel().attr(RECORDED).get())) {
                return;
            }
            ctx.channel().attr(RECORDED).set(Boolean.TRUE);
            Long startedAt = ctx.channel().attr(STARTED_AT).get();
            if (startedAt == null) {
                return;
            }
            String route = ctx.channel().attr(ROUTE).get();
            String method = ctx.channel().attr(METHOD).get();
            Timer.builder(HarnessMetrics.HTTP_REQUESTS)
                    .description("HTTP requests by route and status")
                    .tag("method", method != null ? method : "UNKNOWN")
                    .tag("route", route != null ? route : UNMATCHED)
                    .tag("status", String.valueOf(response.status().code()))
                    .publishPercentiles(0.5, 0.95, 0.99)
                    .register(Metrics.globalRegistry)
                    .record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
        } catch (RuntimeException ignored) {
            // Metrics never get to break an answer that was already built.
        }
    }

    private String routeOf(FullHttpRequest request) {
        try {
            String path = new QueryStringDecoder(request.uri()).path();
            Router.Match match = router.match(request.method(), path);
            return match != null ? match.pattern() : UNMATCHED;
        } catch (RuntimeException e) {
            return UNMATCHED;
        }
    }
}

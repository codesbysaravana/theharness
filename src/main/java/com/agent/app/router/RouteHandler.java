package com.agent.app.router;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.FullHttpRequest;

@FunctionalInterface
public interface RouteHandler {
    void handle(ChannelHandlerContext ctx, FullHttpRequest req) throws Exception;
}

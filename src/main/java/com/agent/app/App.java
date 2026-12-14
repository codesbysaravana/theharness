package com.agent.app;

import java.io.IOException;
import java.time.ZonedDateTime;
import java.util.HashSet;
import java.util.Set;

import com.agent.app.auth.AuthFilter;
import com.agent.app.auth.AuthVerifier;
import com.agent.app.config.Config;
import com.agent.app.handlers.OpenaiHandler;
import com.agent.app.router.DispatcherHandler;
import com.agent.app.router.Router;
import com.agent.app.runs.FileRunStore;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStatus;
import com.agent.app.runs.RunStore;
import com.agent.app.services.LLMService;
import com.agent.app.tools.DockerCommandTool;
import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.cors.CorsConfig;
import io.netty.handler.codec.http.cors.CorsConfigBuilder;
import io.netty.handler.codec.http.cors.CorsHandler;
import io.netty.util.CharsetUtil;

public class App {
    private static final int port = 8082;

    public static void main(String[] args) throws IOException {
        ToolRegistry tools = new ToolRegistry();
        tools.register(new Tool(
                "get_current_time",
                "Returns the current server date and time with timezone.",
                null,
                argsNode -> ZonedDateTime.now().toString()
        ));
        tools.register(DockerCommandTool.create());

        RunStore runStore = new FileRunStore();
        reapOrphanedSandboxes(runStore);
        LLMService llmService = new LLMService(tools, runStore, DockerCommandTool::removeContainerQuietly);
        Router router = new Router();

        router.addRoute(HttpMethod.GET, "/health", (ctx, req) -> {
            byte[] bytes = "{\"status\":\"ok\"}".getBytes(CharsetUtil.UTF_8);
            FullHttpResponse res = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.wrappedBuffer(bytes));
            res.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpHeaderValues.APPLICATION_JSON);
            res.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
            if (HttpUtil.isKeepAlive(req)) {
                res.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
                ctx.writeAndFlush(res);
            } else {
                ctx.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE);
            }
        });
        
        AuthVerifier authVerifier = new AuthVerifier(Config.getJwtSecret(), Config.getAuthServiceUrl());

        OpenaiHandler chatHandler = new OpenaiHandler(llmService);
        router.addRoute(HttpMethod.GET, "/runs", AuthFilter.requireAuth(authVerifier, chatHandler::listRuns));
        router.addRoute(HttpMethod.GET, "/runs/{id}", AuthFilter.requireAuth(authVerifier, chatHandler::getRun));
        router.addRoute(HttpMethod.GET, "/runs/{id}/events", AuthFilter.requireAuth(authVerifier, chatHandler::streamRunEvents));
        router.addRoute(HttpMethod.POST, "/chat", AuthFilter.requireAuth(authVerifier, chatHandler));
        router.addRoute(HttpMethod.POST, "/resume", AuthFilter.requireAuth(authVerifier, chatHandler::resume));

        EventLoopGroup bossGroup = new NioEventLoopGroup(1); //for now 1thread acccepts
        EventLoopGroup workerGroup = new NioEventLoopGroup(); //2xCpu cores default

        try {
            ServerBootstrap b = new ServerBootstrap()
                    .group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        protected void initChannel(SocketChannel ch) {
                            ChannelPipeline p = ch.pipeline();
                            p.addLast(new HttpServerCodec()); // bytes -> httpRequest
                            p.addLast(new HttpObjectAggregator(65536)); // chunks httpRequest to FullHttpRequest
                            p.addLast(createCorsHandler());
                            p.addLast(new DispatcherHandler(router));
                        }
                    });

            ChannelFuture f = b.bind(port).sync();
            System.out.println("Server started on port " + port);
            f.channel().closeFuture().sync(); //server alive, (like a while loop)

        } catch (Exception e) {
            System.out.print(e);
        } finally {
            workerGroup.shutdownGracefully();
            bossGroup.shutdownGracefully();
        }   
    }

    /**
     * A harness that dies mid-run leaves its containers behind. At startup, keep the containers whose
     * run is still unfinished (the run adopts them by name when it resumes) and remove the rest.
     */
    private static void reapOrphanedSandboxes(RunStore runStore) {
        Set<String> liveRunIds = new HashSet<>();
        for (RunRecord record : runStore.listAll()) {
            if (record.status == RunStatus.IN_PROGRESS || record.status == RunStatus.RUNNING) {
                liveRunIds.add(record.runId);
            }
        }
        int reaped = DockerCommandTool.sweepOrphans(liveRunIds);
        if (reaped > 0) {
            System.out.println("Reaped " + reaped + " sandbox container(s) left behind by an earlier harness process");
        }
    }

    public static CorsHandler createCorsHandler() {
        CorsConfig corsConfig = CorsConfigBuilder.forAnyOrigin()
                .allowedRequestMethods(HttpMethod.GET, HttpMethod.POST, HttpMethod.OPTIONS)
                .allowedRequestHeaders(HttpHeaderNames.CONTENT_TYPE, HttpHeaderNames.AUTHORIZATION)
                .build();
        return new CorsHandler(corsConfig);
    }
}
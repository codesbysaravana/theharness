package com.auth;
//using layered architecture here         
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import com.auth.config.Config;
import com.auth.handler.AuthHandler;
import com.auth.infrastructure.db.SchemaBootstrap;
import com.auth.infrastructure.db.repository.PostgresUserRepository;
import com.auth.infrastructure.redis.repository.RedisSessionRepository;
import com.auth.service.AuthService;
import com.auth.service.UserReconciler;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;

public class Main {

    /**
     * The one place the service's port lives: the bind, the startup line and the Boot Admin
     * registration all read it. The startup line used to announce 8082 while the server bound 8081,
     * so the log and the admin page pointed health checks at a port nothing was listening on.
     */
    static final int AUTH_PORT = 8081;

    public static void main(String[] args) throws Exception {
        System.setProperty("java.net.preferIPv4Stack", "true"); //force ipv4 for neon//by default jvm uses both ipv4and6

        // Fail-fast configuration validation: abort startup immediately if JWT_SECRET is missing or invalid
        Config config = Config.loadConfig();
        System.out.println("Config verified: JWT secret configured (" + config.jwtConfig().secret().length() + " chars).");

        // A database with no tables is a working database as far as Hikari is concerned, so a
        // fresh install used to come up healthy and then refuse every signup.
        SchemaBootstrap.applyIfEmpty();

        AuthService authService = new AuthService();
        // Sessions of an account deleted straight in Postgres are ended here, once per interval. The
        // request path stays a signature check plus one Redis read.
        UserReconciler reconciler = new UserReconciler(
                new PostgresUserRepository(),
                new RedisSessionRepository(),
                UserReconciler.intervalFromEnv()
        );
        reconciler.start();

        EventLoopGroup bossGroup = new NioEventLoopGroup(); //connections
        EventLoopGroup workerGroup = new NioEventLoopGroup(); //all traffic

        try {
            ServerBootstrap server = new ServerBootstrap();
            server.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(new HttpServerCodec());
                        ch.pipeline().addLast(new HttpObjectAggregator(65536));
                        ch.pipeline().addLast(new AuthHandler(authService));
                    }
                });

                System.out.println("Starting auth service on port " + AUTH_PORT + "...");
                registeredWithBootAdmin();

                ChannelFuture f = server.bind(AUTH_PORT).sync();
                f.channel().closeFuture().sync();
        } finally {
            reconciler.close();
            bossGroup.shutdownGracefully();
            workerGroup.shutdownGracefully();
        }
    }

    /** What Boot Admin is told about this service. Every URL in it is the port the server binds. */
    static String bootAdminRegistration() {
        String base = "http://localhost:" + AUTH_PORT;
        return "{" +
            "\"name\": \"auth-service\"," +
            "\"healthUrl\": \"" + base + "/health\"," +
            "\"managementUrl\": \"" + base + "\"," +
            "\"serviceUrl\": \"" + base + "\"" +
            "}";
    }

    private static void registeredWithBootAdmin() {
        try {
            String payload = bootAdminRegistration();

            HttpClient client = HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + AUTH_PORT + "/instances"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            
             client.send(request, HttpResponse.BodyHandlers.ofString());
        System.out.println("Registered with Spring Boot Admin!");
    } catch (Exception e) {
        System.err.println("Failed to register with Boot Admin: " + e.getMessage());
        }
    }
}
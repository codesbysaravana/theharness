package com.agent.app.router;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.netty.handler.codec.http.HttpMethod;

public class Router {

    private final Map<String, RouteHandler> routes = new ConcurrentHashMap<>();

    public void addRoute(HttpMethod method, String path, RouteHandler handler) {
        routes.put(method.name() + ":" + path, handler);
        System.out.println("Registered route: " + method.name() + " " + path);
    }

    public RouteHandler getHandler(HttpMethod method, String path) {
        return routes.get(method.name() + ":" + path);
    }
}

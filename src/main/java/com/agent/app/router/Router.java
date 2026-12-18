package com.agent.app.router;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.util.AttributeKey;

public class Router {

    public static final AttributeKey<Map<String, String>> PATH_PARAMS_ATTR =
            AttributeKey.valueOf("agenthandler.router.pathParams");

    /**
     * A matched route: the handler, the path parameters, and the template the route was registered
     * with. The template is what a metric labels a request by, so two runs are one time series.
     */
    public record Match(RouteHandler handler, Map<String, String> params, String pattern) {}

    private record PatternRoute(HttpMethod method, String[] segments, RouteHandler handler, String pattern) {}

    private final Map<String, RouteHandler> exactRoutes = new ConcurrentHashMap<>();
    private final List<PatternRoute> patternRoutes = new CopyOnWriteArrayList<>();

    public void addRoute(HttpMethod method, String path, RouteHandler handler) {
        if (path.contains("{")) {
            patternRoutes.add(new PatternRoute(method, splitSegments(path), handler, path));
        } else {
            exactRoutes.put(method.name() + ":" + path, handler);
        }
        System.out.println("Registered route: " + method.name() + " " + path);
    }

    public RouteHandler getHandler(HttpMethod method, String path) {
        Match m = match(method, path);
        return m != null ? m.handler() : null;
    }

    public Match match(HttpMethod method, String path) {
        RouteHandler exact = exactRoutes.get(method.name() + ":" + path);
        if (exact != null) {
            return new Match(exact, Map.of(), path);
        }

        String[] incoming = splitSegments(path);
        for (PatternRoute route : patternRoutes) {
            if (!route.method().equals(method) || route.segments().length != incoming.length) {
                continue;
            }
            Map<String, String> params = matchSegments(route.segments(), incoming);
            if (params != null) {
                return new Match(route.handler(), params, route.pattern());
            }
        }
        return null;
    }

    public static String pathParam(ChannelHandlerContext ctx, String name) {
        Map<String, String> params = ctx.channel().attr(PATH_PARAMS_ATTR).get();
        return params != null ? params.get(name) : null;
    }

    private static Map<String, String> matchSegments(String[] pattern, String[] incoming) {
        Map<String, String> params = new HashMap<>();
        for (int i = 0; i < pattern.length; i++) {
            String pat = pattern[i];
            String val = incoming[i];
            if (pat.startsWith("{") && pat.endsWith("}") && pat.length() > 2) {
                if (val.isEmpty()) {
                    return null;
                }
                params.put(pat.substring(1, pat.length() - 1), val);
            } else if (!pat.equals(val)) {
                return null;
            }
        }
        return params;
    }

    private static String[] splitSegments(String path) {
        String trimmed = path == null ? "" : path;
        if (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        if (trimmed.isEmpty()) {
            return new String[0];
        }
        List<String> parts = new ArrayList<>();
        for (String seg : trimmed.split("/", -1)) {
            parts.add(seg);
        }
        return parts.toArray(String[]::new);
    }
}

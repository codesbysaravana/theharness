package com.agent.app;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpServer;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

/**
 * A small Prometheus endpoint for the JVM the harness runs in.
 *
 * <p>It serves heap, non-heap, buffer and GC metrics plus the harness's own meters on
 * {@code /metrics} and nothing else: no run data, no prompts, no tool output. It binds to loopback by default so only a Prometheus on the same
 * host can scrape it, and a failure to start it never stops the harness.
 */
public final class MetricsServer {

    private static final String DEFAULT_BIND = "127.0.0.1";
    private static final int DEFAULT_PORT = 9091;

    private static HttpServer server;
    private static PrometheusMeterRegistry registry;
    private static JvmGcMetrics gcMetrics;

    private MetricsServer() {}

    public static synchronized void start() {
        if (server != null) {
            return;
        }

        String bind = value("METRICS_BIND", DEFAULT_BIND);
        int port = port("METRICS_PORT", DEFAULT_PORT);

        registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        // The harness records its own meters on the global registry, which is a no-op until a real
        // registry joins it. This is that moment: from here on, every counter the run path and the
        // HTTP pipeline record is exported below.
        Metrics.addRegistry(registry);
        new JvmMemoryMetrics().bindTo(registry);
        gcMetrics = new JvmGcMetrics();
        gcMetrics.bindTo(registry);

        try {
            HttpServer http = HttpServer.create(new InetSocketAddress(bind, port), 0);
            http.createContext("/metrics", exchange -> {
                byte[] body = registry.scrape().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            http.setExecutor(Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "metrics-http");
                thread.setDaemon(true);
                return thread;
            }));
            http.start();
            server = http;
            System.out.println("[metrics] serving http://" + bind + ":" + port + "/metrics");
        } catch (Exception e) {
            System.err.println("[metrics] metrics endpoint not started: " + e.getMessage());
        }
    }

    public static synchronized void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (gcMetrics != null) {
            gcMetrics.close();
            gcMetrics = null;
        }
        if (registry != null) {
            Metrics.removeRegistry(registry);
            registry.close();
            registry = null;
        }
    }

    private static String value(String key, String fallback) {
        String raw = System.getenv(key);
        return (raw == null || raw.isBlank()) ? fallback : raw.trim();
    }

    private static int port(String key, int fallback) {
        String raw = System.getenv(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 && parsed < 65536 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}

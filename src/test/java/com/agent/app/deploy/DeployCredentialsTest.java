package com.agent.app.deploy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/**
 * What the deployment files must not carry, and what they must do instead. A manifest in a public
 * repository is a published credential the moment it holds one, so these read the files the way a
 * reviewer would.
 */
class DeployCredentialsTest {

    private static final Path ROOT = Path.of("").toAbsolutePath();

    @Test
    void theClusterPostgresHasNoPasswordInTheManifest() throws IOException {
        String stack = Files.readString(ROOT.resolve("deploy/eks/stack.yaml"));

        assertFalse(stack.contains("POSTGRES_PASSWORD, value:"),
                "the database password comes from a Secret, never from the manifest");
        assertTrue(stack.contains("secretKeyRef"), "the password is read from a Secret");
        assertTrue(stack.contains("name: theharness-pg"), "and from the Secret the deploy script fills");
    }

    @Test
    void theMetricsPortIsLoopbackUnlessAPrometheusScrapesIt() throws IOException {
        String harness = Files.readString(ROOT.resolve("deploy/helm/theharness/templates/harness.yaml"));

        assertTrue(harness.contains("METRICS_BIND"),
                "the harness still reads METRICS_BIND");
        assertTrue(harness.contains("serviceMonitor.enabled"),
                "the bind follows whether a ServiceMonitor is installed");
        assertFalse(harness.contains("METRICS_BIND, value: \"0.0.0.0\""),
                "0.0.0.0 is not hardcoded any more");
    }

    @Test
    void scrapingFromTheClusterOpensThePortToTheMonitoringNamespaceOnly() throws IOException {
        String policy = Files.readString(ROOT.resolve("deploy/helm/theharness/templates/metrics-networkpolicy.yaml"));

        assertTrue(policy.contains("NetworkPolicy"), policy);
        assertTrue(policy.contains("serviceMonitor.namespace"),
                "the allowed namespace is the one the ServiceMonitor names, not the whole cluster");
        assertTrue(policy.contains("port: 9091"), "the policy is about the metrics port");
        assertTrue(policy.contains("port: 8082"), "the API port keeps the access it had");
    }
}

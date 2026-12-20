package com.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/**
 * The startup line and the Boot Admin registration have to describe the port the server actually
 * binds. They did not: the service bound 8081 and announced 8082, so anything that trusted the log
 * or the admin page health-checked a port with nothing on it.
 */
class ServicePortTest {

    private static final Pattern LOCALHOST_PORT = Pattern.compile("localhost:(\\d+)");

    @Test
    void theRegistrationAdvertisesOnlyThePortTheServerBinds() {
        List<Integer> ports = ports(Main.bootAdminRegistration());

        assertFalse(ports.isEmpty(), "the Boot Admin registration names no port at all");
        for (int port : ports) {
            assertEquals(Main.AUTH_PORT, port,
                    "the registration advertises " + port + " while the server binds " + Main.AUTH_PORT);
        }
    }

    @Test
    void theRegistrationDescribesThisService() {
        String payload = Main.bootAdminRegistration();

        assertTrue(payload.contains("\"name\": \"auth-service\""), payload);
        assertTrue(payload.contains(":" + Main.AUTH_PORT + "/health"), payload);
    }

    /** 8081 is what the harness, the Dockerfile and both READMEs point at; changing it is a contract change. */
    @Test
    void thePortIsTheOneTheRestOfTheBuildExpects() {
        assertEquals(8081, Main.AUTH_PORT);
    }

    private static List<Integer> ports(String payload) {
        List<Integer> found = new ArrayList<>();
        Matcher matcher = LOCALHOST_PORT.matcher(payload);
        while (matcher.find()) {
            found.add(Integer.parseInt(matcher.group(1)));
        }
        return found;
    }
}

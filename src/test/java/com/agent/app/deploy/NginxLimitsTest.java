package com.agent.app.deploy;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/**
 * The nginx limits sit in front of the harness, so they have to stay above it. A load test
 * through nginx from one machine should run into MAX_CONCURRENT_RUNS, not into a per-IP ceiling,
 * or it measures nginx.
 */
class NginxLimitsTest {

    private static final Path LIMITS = Path.of("deploy/nginx/theharness-limits.conf");
    private static final Path SITE = Path.of("deploy/nginx/theharness-site.conf");

    @Test
    void theSiteBucketStaysAboveTheHarnessCap() throws IOException {
        String limits = Files.readString(LIMITS);
        String site = Files.readString(SITE);

        int rate = number(limits, "zone=th_site:\\S+ rate=(\\d+)r/s");
        int connections = number(site, "limit_conn th_conn (\\d+)");
        int burst = number(site, "zone=th_site burst=(\\d+)");

        assertTrue(rate >= 200, "per-IP request rate is " + rate + "r/s, too close to the harness cap");
        assertTrue(connections >= 200, "per-IP connections are " + connections + ", a 100-run test needs more");
        assertTrue(burst >= 200, "burst is " + burst);
    }

    @Test
    void signInKeepsATightBucketAndTheLimitsStayOn() throws IOException {
        String limits = Files.readString(LIMITS);

        int authRate = number(limits, "zone=th_auth:\\S+ rate=(\\d+)r/s");
        assertTrue(authRate <= 10, "sign-in bucket is " + authRate + "r/s, and Argon2 is expensive");
        assertTrue(limits.contains("limit_req_status 429"));
        assertTrue(limits.contains("limit_conn_status 503"));
    }

    private static int number(String text, String regex) {
        Matcher matcher = Pattern.compile(regex).matcher(text);
        assertTrue(matcher.find(), "no match for " + regex);
        return Integer.parseInt(matcher.group(1));
    }
}

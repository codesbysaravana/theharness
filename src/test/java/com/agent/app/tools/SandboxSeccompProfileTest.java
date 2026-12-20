package com.agent.app.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * The profile {@code sandbox/seccomp.json} is shipped configuration, and a mistake in it shows up as a
 * sandbox where a tool mysteriously fails. These checks are cheap and run with the rest of the suite:
 * the file parses, it is an allowlist, it still allows the calls every process needs, and the calls it
 * exists to refuse are not in it.
 */
class SandboxSeccompProfileTest {

    private static final Path PROFILE = Path.of("sandbox/seccomp.json");

    private static JsonNode profile() throws Exception {
        assertTrue(Files.exists(PROFILE), "sandbox/seccomp.json is missing from the repository root");
        return new ObjectMapper().readTree(Files.readString(PROFILE));
    }

    private static List<JsonNode> rulesFor(JsonNode profile, String name) {
        List<JsonNode> found = new ArrayList<>();
        for (JsonNode rule : profile.get("syscalls")) {
            for (JsonNode syscall : rule.get("names")) {
                if (name.equals(syscall.asText())) {
                    found.add(rule);
                }
            }
        }
        return found;
    }

    /** A syscall a process needs, allowed without a capability or an argument condition. */
    private static boolean allowedUnconditionally(JsonNode profile, String name) {
        for (JsonNode rule : rulesFor(profile, name)) {
            if ("SCMP_ACT_ALLOW".equals(rule.get("action").asText())
                    && !rule.has("includes")
                    && !rule.has("excludes")
                    && !rule.has("args")) {
                return true;
            }
        }
        return false;
    }

    @Test
    void itIsAnAllowlistThatRefusesEverythingItDoesNotName() throws Exception {
        JsonNode profile = profile();
        assertEquals("SCMP_ACT_ERRNO", profile.get("defaultAction").asText());
        assertTrue(profile.get("defaultErrnoRet").asInt() > 0, "an unnamed syscall must fail, not crash");
        assertTrue(profile.get("archMap").size() > 0, "the architecture map is what pins the ABI");
    }

    @Test
    void itStillAllowsWhatEveryProcessNeeds() throws Exception {
        JsonNode profile = profile();
        // start, threads, memory, the file calls glibc makes on any tool's behalf, and the network
        // calls a build with SANDBOX_NETWORK=bridge needs.
        for (String name : List.of("execve", "futex", "mmap", "mprotect", "openat", "stat",
                "statx", "read", "write", "exit_group", "rt_sigreturn", "epoll_wait",
                "connect", "getrandom", "newfstatat", "prlimit64", "sched_getaffinity")) {
            assertTrue(allowedUnconditionally(profile, name), name + " must be allowed, or nothing starts");
        }
        // Two calls are allowed only under an argument filter: clone (a thread or a fork, never a new
        // namespace) and socket (every family but AF_VSOCK, which reaches the host).
        for (String name : List.of("clone", "socket")) {
            assertTrue(rulesFor(profile, name).stream().anyMatch(r -> "SCMP_ACT_ALLOW".equals(r.get("action").asText())
                            && r.has("args")),
                    name + " must be allowed under an argument filter");
        }
        // A newer glibc calls clone3 first and only falls back to clone when it gets ENOSYS.
        List<JsonNode> clone3 = rulesFor(profile, "clone3");
        assertFalse(clone3.isEmpty(), "clone3 has to have a rule, or thread creation breaks on a new glibc");
        boolean enosys = clone3.stream().anyMatch(r -> "SCMP_ACT_ERRNO".equals(r.get("action").asText())
                && r.path("errnoRet").asInt() == 38);
        assertTrue(enosys, "clone3 must answer ENOSYS, not EPERM, so glibc falls back to clone");
    }

    @Test
    void itRefusesTheCallsASandboxHasNoUseFor() throws Exception {
        JsonNode profile = profile();
        for (String name : List.of("ptrace", "process_vm_readv", "process_vm_writev", "mount", "umount2",
                "unshare", "setns", "chroot", "bpf", "perf_event_open", "init_module", "reboot",
                "sethostname", "settimeofday", "clock_settime", "open_by_handle_at", "iopl")) {
            assertTrue(rulesFor(profile, name).isEmpty(), name + " must not appear in the profile at all");
        }
    }
}

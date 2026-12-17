package com.agent.app.tools;

import com.agent.app.tools.SandboxExecutor.ExecutionResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One bare mirror per cloned repository on the harness host, so the second run that reads a repository
 * clones it from local disk instead of over the network again.
 *
 * <p>The mirror is refreshed only when it is older than the ttl, so a clone can lag the remote by up to
 * that long; that is the trade for not paying the network twice. A mirror that cannot be made or
 * refreshed throws, and the caller clones directly instead, so a cache problem never costs a clone.
 */
final class RepoCache {

    /** How long a mirror may serve clones without asking the remote again. */
    static final Duration DEFAULT_TTL = Duration.ofSeconds(300);

    private static final Duration INIT_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration FETCH_TIMEOUT = Duration.ofMinutes(5);
    private static final String FETCHED_MARKER = "harness-last-fetch";

    private final Path dir;
    private final Duration ttl;
    private final Clock clock;
    private final HostFetchTools.CommandRunner git;
    private final ConcurrentHashMap<Path, ReentrantLock> locks = new ConcurrentHashMap<>();

    RepoCache(Path dir, Duration ttl, Clock clock, HostFetchTools.CommandRunner git) {
        this.dir = dir;
        this.ttl = ttl == null ? DEFAULT_TTL : ttl;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.git = git;
    }

    Path directory() {
        return dir;
    }

    /**
     * The mirror for this url, created on first use and refreshed when it is older than the ttl.
     *
     * @return the mirror path, ready to clone from
     */
    Path ensure(String url) throws IOException, InterruptedException {
        Path mirror = dir.resolve(keyFor(url) + ".git");
        ReentrantLock lock = locks.computeIfAbsent(mirror, key -> new ReentrantLock());
        lock.lock();
        try {
            if (!Files.isDirectory(mirror)) {
                Files.createDirectories(dir);
                ExecutionResult created = git.run(
                        List.of("git", "-c", "credential.helper=", "clone", "--mirror", "--quiet", "--", url, mirror.toString()),
                        INIT_TIMEOUT);
                if (created.exitCode() != 0) {
                    deleteQuietly(mirror);
                    throw new IOException("git clone --mirror failed: " + oneLine(created.output()));
                }
                markFetched(mirror);
                return mirror;
            }
            if (isFresh(mirror)) {
                return mirror;
            }
            ExecutionResult fetched = git.run(
                    List.of("git", "-C", mirror.toString(), "-c", "credential.helper=", "fetch", "--quiet", "--prune", "--no-tags"),
                    FETCH_TIMEOUT);
            if (fetched.exitCode() != 0) {
                throw new IOException("git fetch into the mirror failed: " + oneLine(fetched.output()));
            }
            markFetched(mirror);
            return mirror;
        } finally {
            lock.unlock();
        }
    }

    /** How old the mirror's last refresh is, or -1 when it has never been refreshed. */
    long ageMs(Path mirror) {
        try {
            Path marker = mirror.resolve(FETCHED_MARKER);
            if (!Files.isRegularFile(marker)) {
                return -1L;
            }
            return Math.max(0L, clock.millis() - Files.getLastModifiedTime(marker).toMillis());
        } catch (IOException e) {
            return -1L;
        }
    }

    boolean isFresh(Path mirror) {
        long age = ageMs(mirror);
        return age >= 0L && age < ttl.toMillis();
    }

    /** A directory name for one url: stable, and short enough to read in a listing. */
    static String keyFor(String url) {
        // A trailing slash is the same repository: it must not be a second mirror.
        String trimmed = url == null ? "" : url.trim().replaceAll("/+$", "");
        String name = trimmed;
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replaceAll("\\.git$", "").replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.length() > 40) {
            name = name.substring(0, 40);
        }
        return (name.isEmpty() ? "repo" : name) + "-" + sha256Hex(trimmed).substring(0, 12);
    }

    private void markFetched(Path mirror) throws IOException {
        Path marker = mirror.resolve(FETCHED_MARKER);
        Files.writeString(marker, Long.toString(clock.millis()), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(marker, FileTime.fromMillis(clock.millis()));
    }

    private static void deleteQuietly(Path path) {
        try {
            if (!Files.exists(path)) {
                return;
            }
            try (var walk = Files.walk(path)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // best effort: a half-written mirror is keyed by url and gets rebuilt next time
                    }
                });
            }
        } catch (IOException ignored) {
            // same
        }
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String oneLine(String output) {
        if (output == null) {
            return "";
        }
        String flat = output.trim().replaceAll("\\s+", " ");
        return flat.length() > 300 ? flat.substring(0, 300) + "..." : flat;
    }
}

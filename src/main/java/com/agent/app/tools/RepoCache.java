package com.agent.app.tools;

import com.agent.app.tools.SandboxExecutor.ExecutionResult;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * One bare mirror per cloned repository on the harness host, so the second run that reads a repository
 * clones it from local disk instead of over the network again.
 *
 * <p>The mirrors are held in a Caffeine cache keyed by repository url and ref. It is bounded by weight,
 * and the weight of an entry is the mirror's size on disk, because mirrors differ by orders of magnitude
 * and a count limit says nothing about how much disk they take. When the budget is full the coldest
 * mirror is dropped and its files are deleted with it, so the limit bounds the disk and not just the map.
 * A mirror bigger than the whole budget is served but not kept.
 *
 * <p>The mirror is refreshed only when it is older than the ttl, so a clone can lag the remote by up to
 * that long; that is the trade for not paying the network twice. A mirror that cannot be made or
 * refreshed throws, and the caller clones directly instead, so a cache problem never costs a clone.
 */
final class RepoCache {

    /** How long a mirror may serve clones without asking the remote again. */
    static final Duration DEFAULT_TTL = Duration.ofSeconds(300);

    /** The ref {@code git_clone} asks for today: whatever the remote's default branch is. */
    static final String HEAD = "HEAD";

    /** How much disk the mirrors may take before the least recently used one is dropped. */
    static final long DEFAULT_MAX_WEIGHT_BYTES = 2L * 1024 * 1024 * 1024;

    private static final Duration INIT_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration FETCH_TIMEOUT = Duration.ofMinutes(5);
    private static final String FETCHED_MARKER = "harness-last-fetch";

    /** One mirror per repository and ref. */
    record Key(String url, String ref) {}

    /** A mirror and the bytes it takes, kept together so the cache's weight never has to re-measure it. */
    record Mirror(Path path, long bytes) {}

    private final Path dir;
    private final Duration ttl;
    private final Clock clock;
    private final HostFetchTools.CommandRunner git;
    private final long maxWeightBytes;
    private final Cache<Key, Mirror> mirrors;
    private final AtomicLong heldBytes = new AtomicLong();
    private final LongAdder evictions = new LongAdder();
    private final ConcurrentHashMap<Path, ReentrantLock> locks = new ConcurrentHashMap<>();

    RepoCache(Path dir, Duration ttl, Clock clock, HostFetchTools.CommandRunner git) {
        this(dir, ttl, clock, git, DEFAULT_MAX_WEIGHT_BYTES);
    }

    RepoCache(Path dir, Duration ttl, Clock clock, HostFetchTools.CommandRunner git, long maxWeightBytes) {
        this.dir = dir;
        this.ttl = ttl == null ? DEFAULT_TTL : ttl;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.git = git;
        this.maxWeightBytes = maxWeightBytes > 0 ? maxWeightBytes : DEFAULT_MAX_WEIGHT_BYTES;
        // maximumWeight is what gives the cache a recency order to evict from. The budget is enforced in
        // admit(), before a mirror goes in, because Caffeine's own eviction picks the entry it drops and
        // tells a listener on its maintenance thread, which is no place to delete the mirror a clone in
        // this call is about to read.
        this.mirrors = Caffeine.newBuilder()
                .maximumWeight(this.maxWeightBytes)
                .weigher((Key key, Mirror mirror) -> (int) Math.min(mirror.bytes(), (long) Integer.MAX_VALUE))
                .recordStats()
                .build();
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
        return ensure(url, HEAD);
    }

    /**
     * The mirror for this url and ref, created on first use and refreshed when it is older than the ttl.
     *
     * @return the mirror path, ready to clone from
     */
    Path ensure(String url, String ref) throws IOException, InterruptedException {
        Key key = new Key(normalise(url), ref == null || ref.isBlank() ? HEAD : ref.trim());
        Path mirror = dir.resolve(keyFor(key) + ".git");

        Mirror cached = mirrors.getIfPresent(key);
        if (cached != null && isFresh(cached.path())) {
            return cached.path();
        }

        ReentrantLock lock = locks.computeIfAbsent(mirror, key2 -> new ReentrantLock());
        lock.lock();
        try {
            // Another thread may have built the mirror while this one waited for the lock.
            if (!Files.isDirectory(mirror)) {
                Files.createDirectories(dir);
                ExecutionResult created = git.run(
                        List.of("git", "-c", "credential.helper=", "clone", "--mirror", "--quiet", "--", key.url(), mirror.toString()),
                        INIT_TIMEOUT);
                if (created.exitCode() != 0) {
                    deleteQuietly(mirror);
                    throw new IOException("git clone --mirror failed: " + oneLine(created.output()));
                }
                markFetched(mirror);
            } else if (!isFresh(mirror)) {
                ExecutionResult fetched = git.run(
                        List.of("git", "-C", mirror.toString(), "-c", "credential.helper=", "fetch", "--quiet", "--prune", "--no-tags"),
                        FETCH_TIMEOUT);
                if (fetched.exitCode() != 0) {
                    throw new IOException("git fetch into the mirror failed: " + oneLine(fetched.output()));
                }
                markFetched(mirror);
            }
            admit(key, mirror);
            return mirror;
        } finally {
            lock.unlock();
        }
    }

    /** Hits and misses, as Caffeine has counted them since the cache was built. */
    CacheStats stats() {
        return mirrors.stats();
    }

    /** Mirrors dropped to stay inside the budget, files and all. */
    long evictionCount() {
        return evictions.sum();
    }

    /** Bytes of mirror currently held, the same number the cache is bounded by. */
    long weightBytes() {
        return heldBytes.get();
    }

    long entryCount() {
        return mirrors.estimatedSize();
    }

    /**
     * Put the mirror in the cache, first dropping the coldest mirrors until it fits.
     *
     * <p>The one mirror this call is about to serve is never the victim, and the victim's files go with
     * it: that is what makes the budget a limit on disk rather than on a map. A mirror larger than the
     * whole budget is left out and stays on disk for this clone; the next clone of it reuses the files.
     */
    private synchronized void admit(Key key, Path mirror) {
        long bytes = sizeOnDisk(mirror);
        Mirror previous = mirrors.policy().getIfPresentQuietly(key);
        if (previous != null) {
            // A refreshed mirror replaces its own entry: give the old bytes back before taking the new.
            mirrors.invalidate(key);
            heldBytes.addAndGet(-previous.bytes());
        }
        if (bytes > maxWeightBytes) {
            return;
        }
        var eviction = mirrors.policy().eviction();
        while (heldBytes.get() + bytes > maxWeightBytes && eviction.isPresent()) {
            Map<Key, Mirror> coldest = eviction.get().coldest(1);
            if (coldest.isEmpty()) {
                break;
            }
            Map.Entry<Key, Mirror> victim = coldest.entrySet().iterator().next();
            mirrors.invalidate(victim.getKey());
            heldBytes.addAndGet(-victim.getValue().bytes());
            evictions.increment();
            deleteQuietly(victim.getValue().path());
        }
        mirrors.put(key, new Mirror(mirror, bytes));
        heldBytes.addAndGet(bytes);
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

    static String keyFor(String url) {
        return keyFor(new Key(normalise(url), HEAD));
    }

    /** A directory name for one repository and ref: stable, and short enough to read in a listing. */
    static String keyFor(Key key) {
        String name = key.url();
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replaceAll("\\.git$", "").replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.length() > 40) {
            name = name.substring(0, 40);
        }
        return (name.isEmpty() ? "repo" : name) + "-" + sha256Hex(key.url() + "@" + key.ref()).substring(0, 12);
    }

    /** A trailing slash is the same repository: it must not be a second mirror. */
    private static String normalise(String url) {
        return url == null ? "" : url.trim().replaceAll("/+$", "");
    }

    /** How many bytes a mirror takes on disk, which is what the cache is bounded by. */
    static long sizeOnDisk(Path path) {
        if (path == null || !Files.exists(path)) {
            return 0L;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            return walk.filter(Files::isRegularFile)
                    .mapToLong(file -> {
                        try {
                            return Files.size(file);
                        } catch (IOException e) {
                            return 0L;
                        }
                    })
                    .sum();
        } catch (IOException e) {
            return 0L;
        }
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
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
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

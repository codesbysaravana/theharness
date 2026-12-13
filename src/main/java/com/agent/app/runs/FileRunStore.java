package com.agent.app.runs;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class FileRunStore implements RunStore {

    private static final Pattern SAFE_RUN_ID = Pattern.compile("[A-Za-z0-9_-]+");

    private final Path baseDir;
    private final ObjectMapper mapper;
    private final ConcurrentHashMap<String, Object> ioLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> runLocks = new ConcurrentHashMap<>();

    public FileRunStore() {
        this(Path.of("runs"));
    }

    public FileRunStore(Path baseDir) {
        this.baseDir = Objects.requireNonNull(baseDir, "baseDir must not be null")
                .toAbsolutePath()
                .normalize();
        this.mapper = new ObjectMapper();
        try {
            Files.createDirectories(this.baseDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create runs directory: " + this.baseDir, e);
        }
    }

    @Override
    public void save(RunRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Path target = resolveRunFile(record.runId, ".json");

        synchronized (ioLockFor(record.runId)) {
            Path tempFile = null;
            try {
                tempFile = Files.createTempFile(baseDir, record.runId + ".", ".tmp");
                mapper.writerWithDefaultPrettyPrinter().writeValue(tempFile.toFile(), record);
                moveAtomically(tempFile, target);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to save run record: " + record.runId, e);
            } finally {
                if (tempFile != null) {
                    try {
                        Files.deleteIfExists(tempFile);
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    @Override
    public Optional<RunRecord> load(String runId) {
        Path target = resolveRunFile(runId, ".json");

        synchronized (ioLockFor(runId)) {
            if (!Files.exists(target)) {
                return Optional.empty();
            }
            try {
                return Optional.of(mapper.readValue(target.toFile(), RunRecord.class));
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to load run record: " + runId, e);
            }
        }
    }

    @Override
    public List<RunRecord> listAll() {
        List<Path> jsonFiles;
        try (Stream<Path> stream = Files.list(baseDir)) {
            jsonFiles = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(FileRunStore::lastModifiedMillis).reversed()
                            .thenComparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to list run records in: " + baseDir, e);
        }

        List<RunRecord> records = new ArrayList<>();
        for (Path file : jsonFiles) {
            String fileName = file.getFileName().toString();
            String runId = fileName.substring(0, fileName.length() - ".json".length());
            load(runId).ifPresent(records::add);
        }
        return records;
    }

    @Override
    public RunLock acquireLock(String runId) {
        Path lockFile = resolveRunFile(runId, ".lock");
        ReentrantLock jvmLock = runLocks.computeIfAbsent(runId, k -> new ReentrantLock());
        if (!jvmLock.tryLock()) {
            throw new IllegalStateException("Run is already locked: " + runId);
        }

        FileChannel channel = null;
        FileLock osLock = null;
        try {
            channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            osLock = channel.tryLock();
            if (osLock == null) {
                throw new IllegalStateException("Run is already locked: " + runId);
            }

            FileChannel acquiredChannel = channel;
            FileLock acquiredOsLock = osLock;
            return () -> {
                try {
                    if (acquiredOsLock.isValid()) {
                        acquiredOsLock.release();
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to release lock for run: " + runId, e);
                } finally {
                    closeQuietly(acquiredChannel);
                    jvmLock.unlock();
                }
            };
        } catch (OverlappingFileLockException e) {
            closeQuietly(channel);
            jvmLock.unlock();
            throw new IllegalStateException("Run is already locked: " + runId, e);
        } catch (IOException e) {
            closeQuietly(channel);
            jvmLock.unlock();
            throw new UncheckedIOException("Failed to acquire lock for run: " + runId, e);
        } catch (RuntimeException | Error e) {
            closeQuietly(channel);
            jvmLock.unlock();
            throw e;
        }
    }

    private void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private Path resolveRunFile(String runId, String suffix) {
        if (runId == null || !SAFE_RUN_ID.matcher(runId).matches()) {
            throw new IllegalArgumentException("Invalid runId: " + runId);
        }
        Path resolved = baseDir.resolve(runId + suffix).normalize();
        if (!resolved.startsWith(baseDir)) {
            throw new IllegalArgumentException("Invalid runId path: " + runId);
        }
        return resolved;
    }

    private Object ioLockFor(String runId) {
        return ioLocks.computeIfAbsent(runId, k -> new Object());
    }

    private static long lastModifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static void closeQuietly(FileChannel channel) {
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) {
            }
        }
    }
}

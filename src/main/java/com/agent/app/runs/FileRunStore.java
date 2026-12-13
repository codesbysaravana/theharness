package com.agent.app.runs;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

public class FileRunStore implements RunStore {

    private static final Pattern SAFE_RUN_ID = Pattern.compile("[A-Za-z0-9_-]+");

    private final Path baseDir;
    private final ObjectMapper mapper;
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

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
        Path target = resolveRunFile(record.runId);

        synchronized (lockFor(record.runId)) {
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
        Path target = resolveRunFile(runId);

        synchronized (lockFor(runId)) {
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

    private void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private Path resolveRunFile(String runId) {
        if (runId == null || !SAFE_RUN_ID.matcher(runId).matches()) {
            throw new IllegalArgumentException("Invalid runId: " + runId);
        }
        Path resolved = baseDir.resolve(runId + ".json").normalize();
        if (!resolved.startsWith(baseDir)) {
            throw new IllegalArgumentException("Invalid runId path: " + runId);
        }
        return resolved;
    }

    private Object lockFor(String runId) {
        return locks.computeIfAbsent(runId, k -> new Object());
    }
}

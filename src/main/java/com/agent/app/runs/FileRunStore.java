package com.agent.app.runs;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class FileRunStore implements RunStore {

    private static final Pattern SAFE_RUN_ID = Pattern.compile("[A-Za-z0-9_-]+");
    private static final ConcurrentHashMap<Path, LockEntry> LOCKS = new ConcurrentHashMap<>();

    private static final class LockEntry {
        final ReentrantLock reentrantLock = new ReentrantLock();
        int refs = 0;
        boolean holdsOsLock = false;
    }

    private final Path baseDir;
    private final ObjectMapper mapper;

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
        Path eventsFile = resolveRunFile(record.runId, ".events.jsonl");

        withWriteLock(record.runId, "Failed to save run record: " + record.runId, () -> {
            // If an external caller populated events directly without appendEvent, persist them once
            // into the append-only log instead of keeping a growing events array in the state snapshot.
            if (!Files.exists(eventsFile) && record.events != null && !record.events.isEmpty()) {
                appendEventLines(eventsFile, record.events);
            }
            writeAtomically(metadataSnapshot(record), target);
        });
    }

    @Override
    public void appendEvent(String runId, RunRecord.TraceEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        Path eventsFile = resolveRunFile(runId, ".events.jsonl");
        withWriteLock(runId, "Failed to append event for run: " + runId, () ->
                appendEventLines(eventsFile, List.of(event))
        );
    }

    @Override
    public Optional<RunRecord> load(String runId) {
        Path target = resolveRunFile(runId, ".json");
        Path eventsFile = resolveRunFile(runId, ".events.jsonl");
        Optional<RunRecord> loaded = readWithFallback(target, runId);
        loaded.ifPresent(record -> mergeEventLog(record, eventsFile));
        return loaded;
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }

    private void withWriteLock(String runId, String errorMessage, IoAction action) {
        Path lockFile = resolveRunFile(runId, ".lock");
        LockEntry entry = pin(lockFile);
        entry.reentrantLock.lock();
        FileChannel channel = null;
        FileLock osLock = null;
        try {
            if (!entry.holdsOsLock) {
                channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                osLock = channel.lock();
            }
            action.run();
        } catch (IOException e) {
            throw new UncheckedIOException(errorMessage, e);
        } finally {
            releaseOsLockQuietly(osLock, channel);
            entry.reentrantLock.unlock();
            unpin(lockFile, entry);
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
            readWithFallback(file, runId).ifPresent(records::add);
        }
        return records;
    }

    @Override
    public RunLock acquireLock(String runId) {
        Path lockFile = resolveRunFile(runId, ".lock");
        LockEntry entry = pin(lockFile);
        if (entry.reentrantLock.isHeldByCurrentThread() || !entry.reentrantLock.tryLock()) {
            unpin(lockFile, entry);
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
            entry.holdsOsLock = true;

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
                    entry.holdsOsLock = false;
                    entry.reentrantLock.unlock();
                    unpin(lockFile, entry);
                }
            };
        } catch (OverlappingFileLockException e) {
            closeQuietly(channel);
            entry.reentrantLock.unlock();
            unpin(lockFile, entry);
            throw new IllegalStateException("Run is already locked: " + runId, e);
        } catch (IOException e) {
            closeQuietly(channel);
            entry.reentrantLock.unlock();
            unpin(lockFile, entry);
            throw new UncheckedIOException("Failed to acquire lock for run: " + runId, e);
        } catch (RuntimeException | Error e) {
            closeQuietly(channel);
            entry.reentrantLock.unlock();
            unpin(lockFile, entry);
            throw e;
        }
    }

    int activeLockCount() {
        int count = 0;
        for (Path key : LOCKS.keySet()) {
            if (key.startsWith(baseDir)) {
                count++;
            }
        }
        return count;
    }

    private Optional<RunRecord> readWithFallback(Path target, String runId) {
        Path lockFile = resolveRunFile(runId, ".lock");
        LockEntry entry = pin(lockFile);
        if (!entry.reentrantLock.tryLock()) {
            // An in-process run holds the lock across an LLM call; read the latest committed atomic snapshot.
            unpin(lockFile, entry);
            return readSnapshot(target, runId);
        }
        FileChannel channel = null;
        FileLock osLock = null;
        try {
            if (!entry.holdsOsLock) {
                channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                osLock = channel.tryLock();
                if (osLock == null) {
                    return readSnapshot(target, runId);
                }
            }
            return readSnapshot(target, runId);
        } catch (OverlappingFileLockException e) {
            return readSnapshot(target, runId);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read run record: " + runId, e);
        } finally {
            releaseOsLockQuietly(osLock, channel);
            entry.reentrantLock.unlock();
            unpin(lockFile, entry);
        }
    }

    private void writeAtomically(RunRecord record, Path target) throws IOException {
        Path tempFile = null;
        try {
            tempFile = Files.createTempFile(baseDir, record.runId + ".", ".tmp");
            mapper.writeValue(tempFile.toFile(), record);
            moveAtomically(tempFile, target);
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void appendEventLines(Path eventsFile, List<RunRecord.TraceEvent> events) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (RunRecord.TraceEvent event : events) {
            sb.append(mapper.writeValueAsString(event)).append('\n');
        }
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        try (FileChannel ch = FileChannel.open(
                eventsFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND
        )) {
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) {
                ch.write(buf);
            }
        }
    }

    private void mergeEventLog(RunRecord record, Path eventsFile) {
        if (!Files.exists(eventsFile)) {
            return;
        }
        Map<String, RunRecord.TraceEvent> byId = new LinkedHashMap<>();
        List<RunRecord.TraceEvent> unkeyed = new ArrayList<>();
        if (record.events != null) {
            for (RunRecord.TraceEvent ev : record.events) {
                indexEvent(ev, byId, unkeyed);
            }
        }
        try {
            for (String line : Files.readAllLines(eventsFile, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                RunRecord.TraceEvent ev = mapper.readValue(line, RunRecord.TraceEvent.class);
                indexEvent(ev, byId, unkeyed);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read events log: " + eventsFile, e);
        }
        List<RunRecord.TraceEvent> merged = new ArrayList<>(byId.size() + unkeyed.size());
        merged.addAll(byId.values());
        merged.addAll(unkeyed);
        record.events = merged;
    }

    private static void indexEvent(
            RunRecord.TraceEvent ev,
            Map<String, RunRecord.TraceEvent> byId,
            List<RunRecord.TraceEvent> unkeyed
    ) {
        if (ev.id() != null && !ev.id().isBlank()) {
            byId.put(ev.id(), ev);
        } else {
            unkeyed.add(ev);
        }
    }

    private static RunRecord metadataSnapshot(RunRecord source) {
        RunRecord copy = new RunRecord();
        copy.runId = source.runId;
        copy.userId = source.userId;
        copy.conversationId = source.conversationId;
        copy.turnId = source.turnId;
        copy.status = source.status;
        copy.step = source.step;
        copy.lastResponseId = source.lastResponseId;
        copy.containerId = source.containerId;
        copy.currentToolCalls = source.currentToolCalls == null
                ? new ArrayList<>()
                : new ArrayList<>(source.currentToolCalls);
        copy.events = new ArrayList<>();
        copy.prompt = source.prompt;
        copy.finalResponse = source.finalResponse;
        copy.error = source.error;
        copy.startedAt = source.startedAt;
        copy.admittedAt = source.admittedAt;
        copy.sandboxReadyAt = source.sandboxReadyAt;
        copy.sandboxWaitMs = source.sandboxWaitMs;
        copy.queueWaitMs = source.queueWaitMs;
        copy.firstModelCallAt = source.firstModelCallAt;
        copy.firstToolCallAt = source.firstToolCallAt;
        copy.lastHeartbeatAt = source.lastHeartbeatAt;
        copy.endedAt = source.endedAt;
        copy.totalTokens = source.totalTokens;
        return copy;
    }

    private Optional<RunRecord> readSnapshot(Path target, String runId) {
        if (!Files.exists(target)) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue(target.toFile(), RunRecord.class));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load run record: " + runId, e);
        }
    }

    private LockEntry pin(Path lockFile) {
        return LOCKS.compute(lockFile, (key, existing) -> {
            LockEntry entry = existing != null ? existing : new LockEntry();
            entry.refs++;
            return entry;
        });
    }

    private void unpin(Path lockFile, LockEntry entry) {
        LOCKS.computeIfPresent(lockFile, (key, existing) -> {
            if (existing != entry) {
                return existing;
            }
            existing.refs--;
            return existing.refs == 0 ? null : existing;
        });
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

    private static long lastModifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static void releaseOsLockQuietly(FileLock osLock, FileChannel channel) {
        if (osLock != null) {
            try {
                if (osLock.isValid()) {
                    osLock.release();
                }
            } catch (IOException ignored) {
            }
        }
        closeQuietly(channel);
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

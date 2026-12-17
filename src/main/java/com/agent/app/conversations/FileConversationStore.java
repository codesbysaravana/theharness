package com.agent.app.conversations;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * One JSON file per conversation under {@code conversations/}, written to a temp file and moved into
 * place, so a reader sees the old record or the new one and never half of each.
 *
 * That protects the file, not the read-modify-write that appends a turn: two writers that both read
 * the record before either writes it back leave one turn on the floor. So the store hands out a lock
 * per conversation, held across that round trip, and it is the same shape the run store uses: a
 * re-entrant lock for this process plus an OS file lock, so a second harness process over the same
 * directory waits instead of overwriting.
 *
 * A run is not stored as a file of its own, so "which conversation holds this run" would otherwise
 * mean reading every conversation. The store keeps that answer in a map from run id to conversation
 * id instead: it is filled in as records are saved and from one pass over the directory the first
 * time a lookup misses, and the directory's modified time says whether that pass is still current.
 */
public class FileConversationStore implements ConversationStore {

    private static final Pattern SAFE_CONVERSATION_ID = Pattern.compile("[A-Za-z0-9_-]+");
    private static final String SUFFIX = ".json";
    private static final String LOCK_SUFFIX = ".lock";

    /**
     * One entry per conversation anybody is working on, keyed by lock file and shared by every store
     * in this process. An entry exists only while somebody holds a reference to it, so the map does
     * not grow by one for every conversation the process ever touched.
     */
    private static final ConcurrentHashMap<Path, LockEntry> LOCKS = new ConcurrentHashMap<>();

    private static final class LockEntry {
        final ReentrantLock reentrantLock = new ReentrantLock();
        int refs = 0;
        boolean holdsOsLock = false;
    }

    private final Path baseDir;
    private final ObjectMapper mapper = new ObjectMapper();

    private final ConcurrentHashMap<String, String> conversationByRun = new ConcurrentHashMap<>();
    private final Object indexLock = new Object();
    /** The directory's modified time when the run index was last filled in. */
    private long indexedDirectoryStamp = Long.MIN_VALUE;

    public FileConversationStore() {
        this(Path.of("conversations"));
    }

    public FileConversationStore(Path baseDir) {
        this.baseDir = Objects.requireNonNull(baseDir, "baseDir must not be null")
                .toAbsolutePath()
                .normalize();
        try {
            Files.createDirectories(this.baseDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create conversations directory: " + this.baseDir, e);
        }
    }

    public Path baseDir() {
        return baseDir;
    }

    @Override
    public void save(ConversationRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Path target = resolveFile(record.conversationId);
        Path tempFile = null;
        try {
            tempFile = Files.createTempFile(baseDir, record.conversationId + ".", ".tmp");
            mapper.writeValue(tempFile.toFile(), record);
            moveAtomically(tempFile, target);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to save conversation: " + record.conversationId, e);
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                }
            }
        }
        synchronized (indexLock) {
            indexRuns(record);
            indexedDirectoryStamp = directoryStamp();
        }
    }

    @Override
    public Optional<ConversationRecord> load(String conversationId) {
        Path target = resolveFile(conversationId);
        if (!Files.exists(target)) {
            return Optional.empty();
        }
        return read(target, conversationId);
    }

    @Override
    public Optional<ConversationRecord> findByRunId(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        String conversationId = conversationByRun.get(runId);
        if (conversationId == null) {
            reindexIfDirectoryChanged();
            conversationId = conversationByRun.get(runId);
        }
        return conversationId == null ? Optional.empty() : load(conversationId);
    }

    @Override
    public List<ConversationRecord> listAll() {
        List<ConversationRecord> records = new ArrayList<>();
        for (Path file : jsonFilesNewestFirst()) {
            read(file, conversationIdOf(file)).ifPresent(records::add);
        }
        records.sort(Comparator.comparingLong((ConversationRecord record) -> record.updatedAt)
                .reversed()
                .thenComparing(record -> record.conversationId));
        return records;
    }

    /**
     * A page of the newest conversations. The directory is ordered by modified time, which is one
     * stat per file, and a record is parsed only while the page still has room, so listing twenty of
     * ten thousand conversations reads twenty files instead of ten thousand.
     */
    @Override
    public List<ConversationRecord> listRecent(String userId, Integer limit) {
        if (limit != null && limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        List<ConversationRecord> recent = new ArrayList<>();
        for (Path file : jsonFilesNewestFirst()) {
            if (limit != null && recent.size() >= limit) {
                break;
            }
            read(file, conversationIdOf(file))
                    .filter(record -> ConversationStore.visibleTo(record, userId))
                    .ifPresent(recent::add);
        }
        recent.sort(Comparator.comparingLong((ConversationRecord record) -> record.updatedAt)
                .reversed()
                .thenComparing(record -> record.conversationId));
        return recent;
    }

    /**
     * Refills the run index when the directory changed since it was last read, so a conversation
     * written by another harness process is still found. A save in this process stamps the index, so
     * its own writes never cost a pass.
     */
    private void reindexIfDirectoryChanged() {
        synchronized (indexLock) {
            long stamp = directoryStamp();
            if (stamp == indexedDirectoryStamp) {
                return;
            }
            conversationByRun.clear();
            for (Path file : jsonFilesNewestFirst()) {
                read(file, conversationIdOf(file)).ifPresent(this::indexRuns);
            }
            indexedDirectoryStamp = directoryStamp();
        }
    }

    private void indexRuns(ConversationRecord record) {
        if (record.turns == null) {
            return;
        }
        for (Turn turn : record.turns) {
            if (turn.runId() != null && !turn.runId().isBlank()) {
                conversationByRun.put(turn.runId(), record.conversationId);
            }
        }
    }

    /**
     * The directory's modified time, at the finest resolution the filesystem keeps: two writes in the
     * same millisecond have to be two different stamps, or a rebuild would be skipped.
     */
    private long directoryStamp() {
        try {
            return Files.getLastModifiedTime(baseDir).to(TimeUnit.NANOSECONDS);
        } catch (IOException e) {
            return Long.MIN_VALUE;
        }
    }

    /** Every conversation file, newest modified first, without reading any of them. */
    private List<Path> jsonFilesNewestFirst() {
        try (Stream<Path> stream = Files.list(baseDir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(SUFFIX))
                    .sorted(Comparator.comparingLong(FileConversationStore::lastModifiedMillis).reversed()
                            .thenComparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to list conversations in: " + baseDir, e);
        }
    }

    private Optional<ConversationRecord> read(Path file, String conversationId) {
        try {
            return Optional.of(mapper.readValue(file.toFile(), ConversationRecord.class));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load conversation: " + conversationId, e);
        }
    }

    private static String conversationIdOf(Path file) {
        String name = file.getFileName().toString();
        return name.substring(0, name.length() - SUFFIX.length());
    }

    private static long lastModifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Override
    public ConversationLock acquireLock(String conversationId) {
        Path lockFile = resolveFile(conversationId, LOCK_SUFFIX);
        LockEntry entry = pin(lockFile);
        entry.reentrantLock.lock();
        FileChannel channel = null;
        FileLock osLock = null;
        try {
            if (!entry.holdsOsLock) {
                channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                osLock = channel.lock();
                entry.holdsOsLock = true;
            }
        } catch (IOException e) {
            entry.reentrantLock.unlock();
            unpin(lockFile, entry);
            throw new UncheckedIOException("Failed to lock conversation: " + conversationId, e);
        }

        FileChannel heldChannel = channel;
        FileLock heldOsLock = osLock;
        return () -> {
            try {
                if (heldOsLock != null) {
                    releaseQuietly(heldOsLock, heldChannel);
                    entry.holdsOsLock = false;
                }
            } finally {
                entry.reentrantLock.unlock();
                unpin(lockFile, entry);
            }
        };
    }

    /** How many conversations this process is holding a lock entry for; a test asserts it empties. */
    int activeLockCount() {
        int count = 0;
        for (Path key : LOCKS.keySet()) {
            if (key.startsWith(baseDir)) {
                count++;
            }
        }
        return count;
    }

    private static LockEntry pin(Path lockFile) {
        return LOCKS.compute(lockFile, (key, existing) -> {
            LockEntry entry = existing != null ? existing : new LockEntry();
            entry.refs++;
            return entry;
        });
    }

    private static void unpin(Path lockFile, LockEntry entry) {
        LOCKS.computeIfPresent(lockFile, (key, existing) -> {
            if (existing != entry) {
                return existing;
            }
            existing.refs--;
            return existing.refs == 0 ? null : existing;
        });
    }

    private static void releaseQuietly(FileLock osLock, FileChannel channel) {
        try {
            if (osLock != null && osLock.isValid()) {
                osLock.release();
            }
        } catch (IOException ignored) {
        }
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) {
            }
        }
    }

    private Path resolveFile(String conversationId) {
        return resolveFile(conversationId, SUFFIX);
    }

    private Path resolveFile(String conversationId, String suffix) {
        if (conversationId == null || !SAFE_CONVERSATION_ID.matcher(conversationId).matches()) {
            throw new IllegalArgumentException("Invalid conversationId: " + conversationId);
        }
        Path resolved = baseDir.resolve(conversationId + suffix).normalize();
        if (!resolved.startsWith(baseDir)) {
            throw new IllegalArgumentException("Invalid conversationId path: " + conversationId);
        }
        return resolved;
    }
}

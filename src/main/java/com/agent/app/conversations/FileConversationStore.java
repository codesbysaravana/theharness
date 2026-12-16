package com.agent.app.conversations;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * One JSON file per conversation under {@code conversations/}, written to a temp file and moved into
 * place, so a reader sees the old record or the new one and never half of each.
 *
 * No lock here on purpose: a conversation file is small and replaced atomically, and the append
 * that a turn needs is serialised by {@link ConversationService}. The run record stays the authority
 * for what an execution is doing.
 */
public class FileConversationStore implements ConversationStore {

    private static final Pattern SAFE_CONVERSATION_ID = Pattern.compile("[A-Za-z0-9_-]+");
    private static final String SUFFIX = ".json";

    private final Path baseDir;
    private final ObjectMapper mapper = new ObjectMapper();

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
    }

    @Override
    public Optional<ConversationRecord> load(String conversationId) {
        Path target = resolveFile(conversationId);
        if (!Files.exists(target)) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue(target.toFile(), ConversationRecord.class));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load conversation: " + conversationId, e);
        }
    }

    @Override
    public List<ConversationRecord> listAll() {
        List<Path> files;
        try (Stream<Path> stream = Files.list(baseDir)) {
            files = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(SUFFIX))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to list conversations in: " + baseDir, e);
        }

        List<ConversationRecord> records = new ArrayList<>();
        for (Path file : files) {
            String name = file.getFileName().toString();
            String conversationId = name.substring(0, name.length() - SUFFIX.length());
            load(conversationId).ifPresent(records::add);
        }
        records.sort(Comparator.comparingLong((ConversationRecord record) -> record.updatedAt)
                .reversed()
                .thenComparing(record -> record.conversationId));
        return records;
    }

    private void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private Path resolveFile(String conversationId) {
        if (conversationId == null || !SAFE_CONVERSATION_ID.matcher(conversationId).matches()) {
            throw new IllegalArgumentException("Invalid conversationId: " + conversationId);
        }
        Path resolved = baseDir.resolve(conversationId + SUFFIX).normalize();
        if (!resolved.startsWith(baseDir)) {
            throw new IllegalArgumentException("Invalid conversationId path: " + conversationId);
        }
        return resolved;
    }
}

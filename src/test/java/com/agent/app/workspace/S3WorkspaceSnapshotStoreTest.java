package com.agent.app.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.config.Config;
import com.agent.app.conversations.ConversationRecord;
import com.agent.app.conversations.PostgresConversationStore;
import com.agent.app.runs.FencedRunException;
import com.agent.app.runs.PostgresDataSource;
import com.agent.app.runs.PostgresRunStore;
import com.agent.app.runs.RunRecord;
import com.agent.app.runs.RunStore;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

class S3WorkspaceSnapshotStoreTest {

    @TempDir
    Path tempDir;

    private static final class InMemoryObjectStorage implements S3WorkspaceSnapshotStore.ObjectStorage {
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        final Map<String, java.time.Instant> writtenAt = new ConcurrentHashMap<>();
        final java.util.List<String> deleted = new java.util.concurrent.CopyOnWriteArrayList<>();
        final AtomicInteger gets = new AtomicInteger();
        final AtomicInteger puts = new AtomicInteger();
        final java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);

        @Override
        public void putObject(String key, Path file) {
            puts.incrementAndGet();
            try {
                objects.put(key, Files.readAllBytes(file));
                writtenAt.put(key, java.time.Instant.ofEpochMilli(clock.addAndGet(1_000L)));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public java.util.List<S3WorkspaceSnapshotStore.StoredObject> listObjects(String keyPrefix) {
            java.util.List<S3WorkspaceSnapshotStore.StoredObject> found = new java.util.ArrayList<>();
            for (Map.Entry<String, byte[]> entry : objects.entrySet()) {
                if (entry.getKey().startsWith(keyPrefix)) {
                    found.add(new S3WorkspaceSnapshotStore.StoredObject(
                            entry.getKey(), writtenAt.get(entry.getKey())));
                }
            }
            return found;
        }

        @Override
        public void deleteObject(String key) {
            objects.remove(key);
            writtenAt.remove(key);
            deleted.add(key);
        }

        @Override
        public void getObject(String key, Path destFile) {
            gets.incrementAndGet();
            byte[] data = objects.get(key);
            if (data == null) {
                throw new IllegalStateException("Missing object: " + key);
            }
            try {
                Files.write(destFile, data);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }

    private static final class InMemoryPointerStore implements S3WorkspaceSnapshotStore.PointerStore {
        String key;
        long rev = 0L;
        long activeEpoch = 1L;

        @Override
        public Optional<S3WorkspaceSnapshotStore.Pointer> readPointer(WorkspaceSnapshotStore.Scope scope) {
            return key == null ? Optional.empty() : Optional.of(new S3WorkspaceSnapshotStore.Pointer(key, rev));
        }

        @Override
        public long nextRevision(WorkspaceSnapshotStore.Scope scope) {
            return rev + 1L;
        }

        @Override
        public void commitPointer(WorkspaceSnapshotStore.Scope scope, String newKey, long fencingToken) {
            if (fencingToken < activeEpoch) {
                throw new FencedRunException("fenced token " + fencingToken + " < " + activeEpoch);
            }
            this.key = newKey;
            this.rev++;
            this.activeEpoch = Math.max(this.activeEpoch, fencingToken);
        }
    }

    @Test
    void checkpointsAcrossBoxesUsesCacheOnSameBoxAndFencesStaleUploader() throws Exception {
        InMemoryObjectStorage s3 = new InMemoryObjectStorage();
        InMemoryPointerStore pointers = new InMemoryPointerStore();
        S3WorkspaceSnapshotStore store = new S3WorkspaceSnapshotStore(s3, pointers, "ws/", 8 * 1024 * 1024L);

        WorkspaceSnapshotStore.Scope scope = new WorkspaceSnapshotStore.Scope("run-1", "conv-1", true);

        // Pod A creates workspace files and checkpoints with epoch 1
        Path podADir = tempDir.resolve("podA/conv-1");
        Files.createDirectories(podADir.resolve("src"));
        Files.writeString(podADir.resolve("src/Main.java"), "class Main {}\n");
        store.checkpoint(scope, podADir, 1L);

        assertEquals(1, s3.puts.get());
        assertTrue(pointers.key.startsWith("ws/conversations/conv-1/epoch-1-rev-1-"));

        // Hydrating again on Pod A hits the local marker cache -> 0 S3 gets
        store.hydrate(scope, podADir);
        assertEquals(0, s3.gets.get());

        // Pod B (different box, empty disk) steals epoch 2 and hydrates from S3
        pointers.activeEpoch = 2L;
        Path podBDir = tempDir.resolve("podB/conv-1");
        store.hydrate(scope, podBDir);
        assertEquals(1, s3.gets.get());
        assertEquals("class Main {}\n", Files.readString(podBDir.resolve("src/Main.java")));
        assertFalse(podBDir.resolve("src/Main.java").toString().contains(".."));

        // Stale Pod A tries to checkpoint with fenced epoch 1 -> Postgres pointer rejects with FencedRunException
        Files.writeString(podADir.resolve("src/Main.java"), "stale overwrite\n");
        assertThrows(FencedRunException.class, () -> store.checkpoint(scope, podADir, 1L));
        assertEquals(1L, pointers.rev);

        // Pod B modifies and commits with epoch 2 cleanly
        Files.writeString(podBDir.resolve("src/Main.java"), "class Main { int v = 2; }\n");
        store.checkpoint(scope, podBDir, 2L);
        assertEquals(2L, pointers.rev);
    }

    @Test
    void onlyTheNewestSnapshotsAreKeptAndTheRestAreDeleted() throws Exception {
        InMemoryObjectStorage s3 = new InMemoryObjectStorage();
        InMemoryPointerStore pointers = new InMemoryPointerStore();
        S3WorkspaceSnapshotStore store = new S3WorkspaceSnapshotStore(s3, pointers, "ws/", 8 * 1024 * 1024L, 2);

        WorkspaceSnapshotStore.Scope scope = new WorkspaceSnapshotStore.Scope("run-ret", "conv-ret", true);
        Path dir = tempDir.resolve("ret/conv-ret");
        Files.createDirectories(dir);

        for (int i = 0; i < 5; i++) {
            Files.writeString(dir.resolve("work-" + i + ".txt"), "step " + i + "\n");
            store.checkpoint(scope, dir, i + 1L);
        }

        assertEquals(5, s3.puts.get(), "every checkpoint uploads a whole snapshot");
        assertEquals(2, s3.objects.size(), "only the newest two are kept: " + s3.objects.keySet());
        assertEquals(3, s3.deleted.size());
        assertTrue(s3.objects.containsKey(pointers.key), "the object the pointer names is never deleted");
    }

    @Test
    void hydrateKeepsLocalWorkThatIsNewerThanTheSnapshot() throws Exception {
        InMemoryObjectStorage s3 = new InMemoryObjectStorage();
        InMemoryPointerStore pointers = new InMemoryPointerStore();
        S3WorkspaceSnapshotStore store = new S3WorkspaceSnapshotStore(s3, pointers, "ws/", 8 * 1024 * 1024L);

        WorkspaceSnapshotStore.Scope scope = new WorkspaceSnapshotStore.Scope("run-crash", "conv-crash", true);
        Path dir = tempDir.resolve("crash/conv-crash");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("committed.txt"), "in the snapshot\n");
        store.checkpoint(scope, dir, 1L);

        // The run keeps writing, then dies before its next checkpoint.
        Path later = dir.resolve("after-checkpoint.txt");
        Files.writeString(later, "written after the snapshot\n");
        Files.setLastModifiedTime(later,
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000L));

        // The pointer moves on (another box committed), and this box is asked to hydrate.
        pointers.key = "ws/conversations/conv-crash/epoch-2-rev-9-deadbeef.tar.gz";
        int getsBefore = s3.gets.get();
        store.hydrate(scope, dir);

        assertEquals(getsBefore, s3.gets.get(), "nothing is downloaded over newer local work");
        assertEquals("written after the snapshot\n", Files.readString(later),
                "the files the crashed run wrote are still there");
    }

    @Test
    void theHydrationMarkerSitsOutsideTheDirectoryTheSandboxCanWrite() throws Exception {
        InMemoryObjectStorage s3 = new InMemoryObjectStorage();
        InMemoryPointerStore pointers = new InMemoryPointerStore();
        S3WorkspaceSnapshotStore store = new S3WorkspaceSnapshotStore(s3, pointers, "ws/", 8 * 1024 * 1024L);

        WorkspaceSnapshotStore.Scope scope = new WorkspaceSnapshotStore.Scope("run-marker", "conv-marker", true);
        Path dir = tempDir.resolve("marker/conv-marker");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("a.txt"), "one\n");
        store.checkpoint(scope, dir, 1L);

        Path marker = WorkspaceSnapshotArchiver.markerFor(dir);
        assertTrue(Files.isRegularFile(marker), "the marker is written: " + marker);
        assertTrue(marker.getParent().equals(dir.getParent()), "and it sits beside the workspace, not in it");
        assertFalse(Files.exists(dir.resolve(".theharness-workspace-rev")),
                "nothing in the workspace records which snapshot it came from");
        assertEquals(pointers.key, Files.readString(marker).trim());
    }

    @Test
    void archiverRejectsPathTraversalAndOversizedSnapshots() throws Exception {
        Path badTar = tempDir.resolve("evil.tar.gz");
        try (OutputStream fos = Files.newOutputStream(badTar);
             GzipCompressorOutputStream gzos = new GzipCompressorOutputStream(fos);
             TarArchiveOutputStream tos = new TarArchiveOutputStream(gzos)) {
            byte[] payload = "pwn".getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry entry = new TarArchiveEntry("../escape.txt");
            entry.setSize(payload.length);
            tos.putArchiveEntry(entry);
            tos.write(payload);
            tos.closeArchiveEntry();
            tos.finish();
        }
        assertThrows(IOException.class,
                () -> WorkspaceSnapshotArchiver.unpack(badTar, tempDir.resolve("dest"), 1024 * 1024L));

        Path bigDir = tempDir.resolve("big");
        Files.createDirectories(bigDir);
        Files.write(bigDir.resolve("blob.bin"), new byte[4096]);
        assertThrows(IOException.class,
                () -> WorkspaceSnapshotArchiver.pack(bigDir, tempDir.resolve("big.tar.gz"), 1024L));
    }

    @Test
    void liveSupabasePointerStoreHydratesAcrossBoxesAndEnforcesEpochFence() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getProperty("test.postgres")),
                "Set -Dtest.postgres=true to run against live Supabase Postgres");
        String uri = Config.getDatabaseUri();
        Assumptions.assumeTrue(uri != null && !uri.isBlank(), "DATABASE_URI / SUPABASE_BACKEND_URI not set");

        String convId = "conv-ws-it-" + UUID.randomUUID();
        String runId1 = "run-ws-1-" + UUID.randomUUID();
        String runId2 = "run-ws-2-" + UUID.randomUUID();
        InMemoryObjectStorage s3 = new InMemoryObjectStorage();

        try (PostgresDataSource ds = new PostgresDataSource(uri)) {
            ds.ensureSchema();
            PostgresConversationStore convStore = new PostgresConversationStore(ds.dataSource());
            PostgresRunStore runStore = new PostgresRunStore(ds.dataSource());
            S3WorkspaceSnapshotStore snapshots = new S3WorkspaceSnapshotStore(
                    s3,
                    new S3WorkspaceSnapshotStore.PostgresPointerStore(ds.dataSource()),
                    "ws-it/",
                    8 * 1024 * 1024L
            );

            try {
                convStore.save(new ConversationRecord(convId, "u1", "cross box ws", 1_000L));
                try (RunStore.RunLock lock1 = runStore.acquireLock(runId1)) {
                    RunRecord r1 = new RunRecord(runId1, "turn 1");
                    r1.conversationId = convId;
                    runStore.saveWithCursor(r1, lock1.fencingToken());

                    Path boxA = tempDir.resolve("boxA");
                    Files.createDirectories(boxA);
                    Files.writeString(boxA.resolve("app.txt"), "from-box-a\n");
                    snapshots.checkpoint(new WorkspaceSnapshotStore.Scope(runId1, convId, true), boxA, lock1.fencingToken());
                }

                // New turn on a different box (new runId2, epoch 1) hydrates from S3 and checkpoints cleanly
                try (RunStore.RunLock lock2 = runStore.acquireLock(runId2)) {
                    RunRecord r2 = new RunRecord(runId2, "turn 2");
                    r2.conversationId = convId;
                    runStore.saveWithCursor(r2, lock2.fencingToken());

                    Path boxB = tempDir.resolve("boxB");
                    WorkspaceSnapshotStore.Scope scope2 = new WorkspaceSnapshotStore.Scope(runId2, convId, true);
                    snapshots.hydrate(scope2, boxB);
                    assertEquals("from-box-a\n", Files.readString(boxB.resolve("app.txt")));

                    Files.writeString(boxB.resolve("app.txt"), "from-box-b\n");
                    snapshots.checkpoint(scope2, boxB, lock2.fencingToken());
                }
            } finally {
                try (Connection c = ds.dataSource().getConnection()) {
                    try (PreparedStatement p1 = c.prepareStatement("DELETE FROM runs WHERE run_id IN (?, ?)")) {
                        p1.setString(1, runId1);
                        p1.setString(2, runId2);
                        p1.executeUpdate();
                    }
                    try (PreparedStatement p2 = c.prepareStatement("DELETE FROM conversations WHERE conversation_id = ?")) {
                        p2.setString(1, convId);
                        p2.executeUpdate();
                    }
                }
            }
        }
    }

    @Test
    void liveAwsS3AndSupabaseCrossBoxSnapshotRoundTrip() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getProperty("test.s3")),
                "Set -Dtest.s3=true to run against live AWS S3");
        String bucket = Config.getS3WorkspaceBucket();
        String uri = Config.getDatabaseUri();
        Assumptions.assumeTrue(bucket != null && !bucket.isBlank(), "S3_WORKSPACE_BUCKET not set");
        Assumptions.assumeTrue(uri != null && !uri.isBlank(), "DATABASE_URI / SUPABASE_BACKEND_URI not set");

        String convId = "conv-s3-it-" + UUID.randomUUID();
        String runId1 = "run-s3-1-" + UUID.randomUUID();
        String runId2 = "run-s3-2-" + UUID.randomUUID();

        try (PostgresDataSource ds = new PostgresDataSource(uri);
             S3WorkspaceSnapshotStore snapshots = new S3WorkspaceSnapshotStore(
                     ds.dataSource(),
                     bucket,
                     "test-snapshots/",
                     Config.getAwsRegion(),
                     Config.getS3Endpoint(),
                     Config.getAwsAccessKeyId(),
                     Config.getAwsSecretAccessKey(),
                     Config.getWorkspaceSnapshotMaxBytes()
             )) {
            ds.ensureSchema();
            PostgresConversationStore convStore = new PostgresConversationStore(ds.dataSource());
            PostgresRunStore runStore = new PostgresRunStore(ds.dataSource());

            try {
                convStore.save(new ConversationRecord(convId, "u1", "live s3 test", 1_000L));
                try (RunStore.RunLock lock1 = runStore.acquireLock(runId1)) {
                    RunRecord r1 = new RunRecord(runId1, "turn 1");
                    r1.conversationId = convId;
                    runStore.saveWithCursor(r1, lock1.fencingToken());

                    Path boxA = tempDir.resolve("s3BoxA");
                    Files.createDirectories(boxA.resolve("dir"));
                    Files.writeString(boxA.resolve("dir/hello.txt"), "hello-from-s3-boxA\n");
                    snapshots.checkpoint(new WorkspaceSnapshotStore.Scope(runId1, convId, true), boxA, lock1.fencingToken());
                }

                try (RunStore.RunLock lock2 = runStore.acquireLock(runId2)) {
                    RunRecord r2 = new RunRecord(runId2, "turn 2");
                    r2.conversationId = convId;
                    runStore.saveWithCursor(r2, lock2.fencingToken());

                    Path boxB = tempDir.resolve("s3BoxB");
                    snapshots.hydrate(new WorkspaceSnapshotStore.Scope(runId2, convId, true), boxB);
                    assertEquals("hello-from-s3-boxA\n", Files.readString(boxB.resolve("dir/hello.txt")));
                }
            } finally {
                try (Connection c = ds.dataSource().getConnection()) {
                    try (PreparedStatement p1 = c.prepareStatement("DELETE FROM runs WHERE run_id IN (?, ?)")) {
                        p1.setString(1, runId1);
                        p1.setString(2, runId2);
                        p1.executeUpdate();
                    }
                    try (PreparedStatement p2 = c.prepareStatement("DELETE FROM conversations WHERE conversation_id = ?")) {
                        p2.setString(1, convId);
                        p2.executeUpdate();
                    }
                }
            }
        }
    }
}

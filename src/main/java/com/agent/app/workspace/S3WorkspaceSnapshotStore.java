package com.agent.app.workspace;

import com.agent.app.metrics.HarnessMetrics;
import com.agent.app.runs.FencedRunException;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

/**
 * S3-backed {@link WorkspaceSnapshotStore} using immutable {@code .tar.gz} object keys and
 * Postgres {@code writer_epoch}/{@code workspace_epoch}-fenced pointer commits.
 */
public final class S3WorkspaceSnapshotStore implements WorkspaceSnapshotStore {

    record Pointer(String key, long rev) {}

    /** One stored snapshot, with the time it was written, so retention can keep the newest. */
    record StoredObject(String key, java.time.Instant lastModified) {}

    interface ObjectStorage extends AutoCloseable {
        void putObject(String key, Path file);

        void getObject(String key, Path destFile);

        /** Every object under {@code keyPrefix}, unordered. */
        java.util.List<StoredObject> listObjects(String keyPrefix);

        void deleteObject(String key);

        @Override
        default void close() {}
    }

    interface PointerStore {
        Optional<Pointer> readPointer(Scope scope);

        long nextRevision(Scope scope);

        void commitPointer(Scope scope, String key, long fencingToken);
    }

    private final ObjectStorage objectStorage;
    private final PointerStore pointerStore;
    private final String prefix;
    private final long maxSnapshotBytes;
    private final int retention;

    public S3WorkspaceSnapshotStore(
            DataSource dataSource,
            String bucket,
            String prefix,
            String region,
            String endpointOverride,
            long maxSnapshotBytes
    ) {
        this(dataSource, bucket, prefix, region, endpointOverride, null, null, maxSnapshotBytes);
    }

    public S3WorkspaceSnapshotStore(
            DataSource dataSource,
            String bucket,
            String prefix,
            String region,
            String endpointOverride,
            String accessKeyId,
            String secretAccessKey,
            long maxSnapshotBytes
    ) {
        this(dataSource, bucket, prefix, region, endpointOverride, accessKeyId, secretAccessKey,
                maxSnapshotBytes, 3);
    }

    public S3WorkspaceSnapshotStore(
            DataSource dataSource,
            String bucket,
            String prefix,
            String region,
            String endpointOverride,
            String accessKeyId,
            String secretAccessKey,
            long maxSnapshotBytes,
            int retention
    ) {
        this(
                new AwsS3ObjectStorage(bucket, region, endpointOverride, accessKeyId, secretAccessKey),
                new PostgresPointerStore(dataSource),
                prefix,
                maxSnapshotBytes,
                retention
        );
    }

    S3WorkspaceSnapshotStore(
            ObjectStorage objectStorage,
            PointerStore pointerStore,
            String prefix,
            long maxSnapshotBytes
    ) {
        this(objectStorage, pointerStore, prefix, maxSnapshotBytes, 3);
    }

    S3WorkspaceSnapshotStore(
            ObjectStorage objectStorage,
            PointerStore pointerStore,
            String prefix,
            long maxSnapshotBytes,
            int retention
    ) {
        this.objectStorage = Objects.requireNonNull(objectStorage, "objectStorage must not be null");
        this.pointerStore = Objects.requireNonNull(pointerStore, "pointerStore must not be null");
        String cleanPrefix = (prefix == null || prefix.isBlank()) ? "workspaces/" : prefix.trim();
        this.prefix = cleanPrefix.endsWith("/") ? cleanPrefix : cleanPrefix + "/";
        this.maxSnapshotBytes = Math.max(1024L, maxSnapshotBytes);
        this.retention = Math.max(0, retention);
    }

    @Override
    public void hydrate(Scope scope, Path localWorkspaceDir) {
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(localWorkspaceDir, "localWorkspaceDir must not be null");

        Optional<Pointer> remote = pointerStore.readPointer(scope);
        if (remote.isEmpty() || remote.get().key() == null || remote.get().key().isBlank()) {
            return;
        }
        String remoteKey = remote.get().key();
        Path marker = WorkspaceSnapshotArchiver.markerFor(localWorkspaceDir);
        if (Files.isRegularFile(marker)) {
            try {
                String localKey = Files.readString(marker, StandardCharsets.UTF_8).trim();
                if (remoteKey.equals(localKey)) {
                    return; // Cache hit on same box: 0ms S3 skip
                }
            } catch (IOException ignored) {
            }
        }
        if (localIsNewerThanTheSnapshot(marker, localWorkspaceDir)) {
            // Unpacking replaces the directory, which would throw away work a run wrote after the last
            // checkpoint. A crashed run is exactly the case this is for, so keep what is on disk and
            // let the next checkpoint carry it.
            System.out.println("Keeping the local workspace " + localWorkspaceDir
                    + ": it holds work newer than snapshot " + remoteKey);
            return;
        }

        Path tempTar = null;
        try {
            tempTar = Files.createTempFile("workspace-hydrate-", ".tar.gz");
            objectStorage.getObject(remoteKey, tempTar);
            WorkspaceSnapshotArchiver.unpack(tempTar, localWorkspaceDir, maxSnapshotBytes);
            writeMarker(localWorkspaceDir, remoteKey);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to hydrate workspace from S3: " + remoteKey, e);
        } finally {
            deleteFileQuietly(tempTar);
        }
    }

    @Override
    public void checkpoint(Scope scope, Path localWorkspaceDir, long fencingToken) {
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(localWorkspaceDir, "localWorkspaceDir must not be null");
        if (!Files.isDirectory(localWorkspaceDir)) {
            return;
        }

        Path tempTar = null;
        try {
            tempTar = Files.createTempFile("workspace-checkpoint-", ".tar.gz");
            long entryCount = WorkspaceSnapshotArchiver.pack(localWorkspaceDir, tempTar, maxSnapshotBytes);
            if (entryCount == 0L) {
                return;
            }
            long nextRev = pointerStore.nextRevision(scope);
            String kindDir = scope.conversation() ? "conversations/" : "runs/";
            String key = prefix + kindDir + scope.id()
                    + "/epoch-" + Math.max(0L, fencingToken)
                    + "-rev-" + nextRev
                    + "-" + UUID.randomUUID().toString().substring(0, 8)
                    + ".tar.gz";

            objectStorage.putObject(key, tempTar);
            pointerStore.commitPointer(scope, key, fencingToken);
            writeMarker(localWorkspaceDir, key);
            pruneOldSnapshots(scope, key);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to checkpoint workspace to S3 for " + scope.id(), e);
        } finally {
            deleteFileQuietly(tempTar);
        }
    }

    @Override
    public void close() {
        objectStorage.close();
    }

    private void writeMarker(Path localWorkspaceDir, String key) throws IOException {
        Path marker = WorkspaceSnapshotArchiver.markerFor(localWorkspaceDir);
        Path parent = marker.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(marker, key, StandardCharsets.UTF_8);
    }

    /**
     * Whether this directory holds work the snapshot does not. A marker older than a file means the file
     * was written after the last checkpoint. No marker at all means nothing here has ever been
     * checkpointed, so anything in it is unsaved.
     */
    static boolean localIsNewerThanTheSnapshot(Path marker, Path localWorkspaceDir) {
        try {
            if (!Files.isDirectory(localWorkspaceDir)) {
                return false;
            }
            if (!Files.isRegularFile(marker)) {
                try (java.util.stream.Stream<Path> entries = Files.list(localWorkspaceDir)) {
                    return entries.findAny().isPresent();
                }
            }
            long markerTime = Files.getLastModifiedTime(marker).toMillis();
            try (java.util.stream.Stream<Path> walk = Files.walk(localWorkspaceDir)) {
                return walk.filter(Files::isRegularFile)
                        .anyMatch(file -> lastModifiedMillis(file) > markerTime);
            }
        } catch (IOException e) {
            return false;
        }
    }

    private static long lastModifiedMillis(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * Keeps the newest {@code retention} snapshots for this conversation and deletes the rest. Every
     * checkpoint writes a whole tarball and the pointer only ever moves forward, so without this the
     * bucket grows with every step of every run and nothing ever removes it.
     */
    private void pruneOldSnapshots(WorkspaceSnapshotStore.Scope scope, String keepKey) {
        if (retention < 1) {
            return;
        }
        String scopePrefix = prefix + (scope.conversation() ? "conversations/" : "runs/") + scope.id() + "/";
        java.util.List<StoredObject> objects;
        try {
            objects = new java.util.ArrayList<>(objectStorage.listObjects(scopePrefix));
        } catch (RuntimeException e) {
            System.err.println("Could not list snapshots under " + scopePrefix + ": " + e.getMessage());
            return;
        }
        objects.sort(java.util.Comparator.comparing(StoredObject::lastModified).reversed());
        int kept = 0;
        for (StoredObject object : objects) {
            if (object.key().equals(keepKey) || kept < retention) {
                kept++;
                continue;
            }
            try {
                objectStorage.deleteObject(object.key());
            } catch (RuntimeException e) {
                System.err.println("Could not delete old snapshot " + object.key() + ": " + e.getMessage());
            }
        }
    }

    private static void deleteFileQuietly(Path file) {
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
            }
        }
    }

    private static final class AwsS3ObjectStorage implements ObjectStorage {
        private final S3Client s3;
        private final String bucket;

        AwsS3ObjectStorage(
                String bucket,
                String region,
                String endpointOverride,
                String accessKeyId,
                String secretAccessKey
        ) {
            if (bucket == null || bucket.isBlank()) {
                throw new IllegalArgumentException("S3_WORKSPACE_BUCKET must not be blank");
            }
            this.bucket = bucket.trim();
            S3ClientBuilder builder = S3Client.builder()
                    .httpClientBuilder(UrlConnectionHttpClient.builder())
                    .region(Region.of((region == null || region.isBlank()) ? "ap-south-1" : region.trim()));
            if (accessKeyId != null && !accessKeyId.isBlank()
                    && secretAccessKey != null && !secretAccessKey.isBlank()) {
                builder.credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKeyId.trim(), secretAccessKey.trim())));
            }
            if (endpointOverride != null && !endpointOverride.isBlank()) {
                builder.endpointOverride(URI.create(endpointOverride.trim())).forcePathStyle(true);
            }
            this.s3 = builder.build();
        }

        @Override
        public void putObject(String key, Path file) {
            s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key).build(), file);
        }

        @Override
        public java.util.List<StoredObject> listObjects(String keyPrefix) {
            java.util.List<StoredObject> found = new java.util.ArrayList<>();
            software.amazon.awssdk.services.s3.model.ListObjectsV2Request request =
                    software.amazon.awssdk.services.s3.model.ListObjectsV2Request.builder()
                            .bucket(bucket)
                            .prefix(keyPrefix)
                            .build();
            for (software.amazon.awssdk.services.s3.model.S3Object object
                    : s3.listObjectsV2(request).contents()) {
                found.add(new StoredObject(object.key(), object.lastModified()));
            }
            return found;
        }

        @Override
        public void deleteObject(String key) {
            s3.deleteObject(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .build());
        }

        @Override
        public void getObject(String key, Path destFile) {
            try {
                Files.deleteIfExists(destFile);
            } catch (IOException ignored) {
            }
            s3.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build(), destFile);
        }

        @Override
        public void close() {
            s3.close();
        }
    }

    static final class PostgresPointerStore implements PointerStore {
        private final DataSource dataSource;

        PostgresPointerStore(DataSource dataSource) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        }

        @Override
        public Optional<Pointer> readPointer(Scope scope) {
            String sql = scope.conversation()
                    ? "SELECT workspace_key, workspace_rev FROM conversations WHERE conversation_id = ?"
                    : "SELECT workspace_key, workspace_rev FROM runs WHERE run_id = ?";
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, scope.id());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    String key = rs.getString("workspace_key");
                    long rev = rs.getLong("workspace_rev");
                    return key == null ? Optional.empty() : Optional.of(new Pointer(key, rev));
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to read workspace pointer for " + scope.id(), e);
            }
        }

        @Override
        public long nextRevision(Scope scope) {
            String sql = scope.conversation()
                    ? "SELECT workspace_rev FROM conversations WHERE conversation_id = ?"
                    : "SELECT workspace_rev FROM runs WHERE run_id = ?";
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, scope.id());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) + 1L : 1L;
                }
            } catch (SQLException e) {
                return 1L;
            }
        }

        @Override
        public void commitPointer(Scope scope, String key, long fencingToken) {
            if (fencingToken <= 0L) {
                HarnessMetrics.runFenced();
                throw new FencedRunException("Valid fencing token required to commit workspace pointer");
            }
            if (scope.conversation()) {
                String sql = """
                        UPDATE conversations c
                        SET workspace_key = ?,
                            workspace_rev = c.workspace_rev + 1,
                            workspace_epoch = GREATEST(c.workspace_epoch, ?)
                        FROM runs r
                        WHERE c.conversation_id = ?
                          AND r.run_id = ?
                          AND r.writer_epoch <= ?
                        """;
                try (Connection conn = dataSource.getConnection();
                     PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, key);
                    ps.setLong(2, fencingToken);
                    ps.setString(3, scope.id());
                    ps.setString(4, scope.runId());
                    ps.setLong(5, fencingToken);
                    if (ps.executeUpdate() == 0) {
                        HarnessMetrics.runFenced();
                        throw new FencedRunException("Workspace commit fenced for conversation: " + scope.id());
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException("Failed to commit conversation workspace pointer: " + scope.id(), e);
                }
            } else {
                String sql = """
                        UPDATE runs
                        SET workspace_key = ?,
                            workspace_rev = workspace_rev + 1
                        WHERE run_id = ? AND writer_epoch <= ?
                        """;
                try (Connection conn = dataSource.getConnection();
                     PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, key);
                    ps.setString(2, scope.id());
                    ps.setLong(3, fencingToken);
                    if (ps.executeUpdate() == 0) {
                        HarnessMetrics.runFenced();
                        throw new FencedRunException("Workspace commit fenced for run: " + scope.id());
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException("Failed to commit run workspace pointer: " + scope.id(), e);
                }
            }
        }
    }
}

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

    interface ObjectStorage extends AutoCloseable {
        void putObject(String key, Path file);

        void getObject(String key, Path destFile);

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
        this(
                new AwsS3ObjectStorage(bucket, region, endpointOverride, accessKeyId, secretAccessKey),
                new PostgresPointerStore(dataSource),
                prefix,
                maxSnapshotBytes
        );
    }

    S3WorkspaceSnapshotStore(
            ObjectStorage objectStorage,
            PointerStore pointerStore,
            String prefix,
            long maxSnapshotBytes
    ) {
        this.objectStorage = Objects.requireNonNull(objectStorage, "objectStorage must not be null");
        this.pointerStore = Objects.requireNonNull(pointerStore, "pointerStore must not be null");
        String cleanPrefix = (prefix == null || prefix.isBlank()) ? "workspaces/" : prefix.trim();
        this.prefix = cleanPrefix.endsWith("/") ? cleanPrefix : cleanPrefix + "/";
        this.maxSnapshotBytes = Math.max(1024L, maxSnapshotBytes);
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
        Path marker = localWorkspaceDir.resolve(WorkspaceSnapshotArchiver.MARKER_FILE);
        if (Files.isRegularFile(marker)) {
            try {
                String localKey = Files.readString(marker, StandardCharsets.UTF_8).trim();
                if (remoteKey.equals(localKey)) {
                    return; // Cache hit on same box: 0ms S3 skip
                }
            } catch (IOException ignored) {
            }
        }

        Path tempTar = null;
        try {
            tempTar = Files.createTempFile("workspace-hydrate-", ".tar.gz");
            objectStorage.getObject(remoteKey, tempTar);
            WorkspaceSnapshotArchiver.unpack(tempTar, localWorkspaceDir, maxSnapshotBytes);
            Files.writeString(localWorkspaceDir.resolve(WorkspaceSnapshotArchiver.MARKER_FILE),
                    remoteKey, StandardCharsets.UTF_8);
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
            Files.writeString(localWorkspaceDir.resolve(WorkspaceSnapshotArchiver.MARKER_FILE),
                    key, StandardCharsets.UTF_8);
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

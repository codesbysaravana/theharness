package com.agent.app.workspace;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Streaming {@code .tar.gz} archiver for workspaces with strict path-traversal and size caps.
 */
final class WorkspaceSnapshotArchiver {

    /**
     * Where the snapshot a directory was hydrated from is written down. It sits next to the directory,
     * not inside it: a sandbox can write anything inside its workspace, and a marker the container can
     * rewrite would let a run convince the host that a stale directory is current.
     */
    static final String MARKER_SUFFIX = ".workspace-rev";

    private WorkspaceSnapshotArchiver() {}

    static Path markerFor(Path workspaceDir) {
        Path dir = workspaceDir.toAbsolutePath().normalize();
        return dir.resolveSibling(dir.getFileName() + MARKER_SUFFIX);
    }

    static long pack(Path sourceDir, Path targetTarGz, long maxUncompressedBytes) throws IOException {
        if (!Files.isDirectory(sourceDir)) {
            return 0L;
        }
        Path realRoot = sourceDir.toRealPath();
        final long[] fileCount = {0L};
        final long[] totalBytes = {0L};

        try (OutputStream fos = new BufferedOutputStream(Files.newOutputStream(targetTarGz));
             GzipCompressorOutputStream gzos = new GzipCompressorOutputStream(fos);
             TarArchiveOutputStream tos = new TarArchiveOutputStream(gzos)) {
            tos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            tos.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);

            Files.walkFileTree(realRoot, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (Files.isSymbolicLink(dir)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Path rel = realRoot.relativize(dir);
                    if (!rel.toString().isEmpty()) {
                        String entryName = toUnixPath(rel) + "/";
                        TarArchiveEntry entry = new TarArchiveEntry(dir.toFile(), entryName);
                        tos.putArchiveEntry(entry);
                        tos.closeArchiveEntry();
                        fileCount[0]++;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (Files.isSymbolicLink(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path rel = realRoot.relativize(file);
                    String entryName = toUnixPath(rel);
                    long size = attrs.size();
                    totalBytes[0] += size;
                    if (totalBytes[0] > maxUncompressedBytes) {
                        throw new IOException("Workspace exceeds snapshot limit (" + maxUncompressedBytes + " bytes)");
                    }
                    TarArchiveEntry entry = new TarArchiveEntry(file.toFile(), entryName);
                    entry.setSize(size);
                    tos.putArchiveEntry(entry);
                    try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                        in.transferTo(tos);
                    }
                    tos.closeArchiveEntry();
                    fileCount[0]++;
                    return FileVisitResult.CONTINUE;
                }
            });
            tos.finish();
        }
        return fileCount[0];
    }

    static void unpack(Path sourceTarGz, Path targetDir, long maxUncompressedBytes) throws IOException {
        Path parent = targetDir.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path staging = (parent != null ? parent : Path.of("."))
                .resolve(targetDir.getFileName() + ".unpack-" + UUID.randomUUID());
        Files.createDirectories(staging);
        Path realStaging = staging.toRealPath();
        long extractedBytes = 0L;

        try (InputStream fis = new BufferedInputStream(Files.newInputStream(sourceTarGz));
             GzipCompressorInputStream gzis = new GzipCompressorInputStream(fis);
             TarArchiveInputStream tis = new TarArchiveInputStream(gzis)) {
            TarArchiveEntry entry;
            while ((entry = tis.getNextEntry()) != null) {
                if (entry.isSymbolicLink() || entry.isLink()) {
                    throw new IOException("Refusing symlink/hardlink in workspace snapshot: " + entry.getName());
                }
                Path dest = safeResolve(realStaging, entry.getName());
                if (entry.isDirectory()) {
                    Files.createDirectories(dest);
                    continue;
                }
                Path destParent = dest.getParent();
                if (destParent != null) {
                    Files.createDirectories(destParent);
                }
                long size = Math.max(0L, entry.getSize());
                extractedBytes += size;
                if (extractedBytes > maxUncompressedBytes) {
                    throw new IOException("Extracted workspace exceeds limit (" + maxUncompressedBytes + " bytes)");
                }
                try (OutputStream out = Files.newOutputStream(dest)) {
                    byte[] buf = new byte[8192];
                    int read;
                    while ((read = tis.read(buf)) != -1) {
                        out.write(buf, 0, read);
                    }
                }
            }
            swapDirectory(staging, targetDir);
        } catch (IOException | RuntimeException e) {
            deleteQuietly(staging);
            throw e;
        }
    }

    private static Path safeResolve(Path realStaging, String rawName) throws IOException {
        if (rawName == null || rawName.isBlank()) {
            throw new IOException("Blank tar entry name");
        }
        String normalized = rawName.replace('\\', '/');
        if (normalized.startsWith("/")) {
            throw new IOException("Absolute tar entry not allowed: " + rawName);
        }
        Path candidate = realStaging.resolve(normalized).normalize();
        if (!candidate.startsWith(realStaging)) {
            throw new IOException("Tar entry escapes workspace root: " + rawName);
        }
        return candidate;
    }

    private static void swapDirectory(Path staging, Path targetDir) throws IOException {
        Path backup = null;
        if (Files.exists(targetDir)) {
            backup = targetDir.resolveSibling(targetDir.getFileName() + ".old-" + UUID.randomUUID());
            moveReplacing(targetDir, backup);
        }
        try {
            moveReplacing(staging, targetDir);
        } catch (IOException | RuntimeException e) {
            if (backup != null && Files.exists(backup) && !Files.exists(targetDir)) {
                try {
                    moveReplacing(backup, targetDir);
                } catch (IOException ignored) {
                }
            }
            throw e;
        } finally {
            if (backup != null) {
                deleteQuietly(backup);
            }
        }
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String toUnixPath(Path rel) {
        return rel.toString().replace('\\', '/');
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}

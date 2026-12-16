package com.agent.app.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void ensuresWorkspaceAndResolvesRelativeAndContainerPaths() {
        WorkspaceManager manager = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = manager.ensureWorkspace("run-42");

        assertTrue(Files.isDirectory(ws));
        assertEquals(ws.resolve("src/app.py"), manager.resolvePath("run-42", "src/app.py"));
        assertEquals(ws.resolve("src/app.py"), manager.resolvePath("run-42", "/workspace/src/app.py"));
        assertEquals(ws, manager.resolvePath("run-42", "/workspace"));
    }

    @Test
    void rejectsTraversalAndAbsolutePathsOutsideWorkspace() {
        WorkspaceManager manager = new WorkspaceManager(tempDir.resolve("workspaces"));

        assertThrows(IllegalArgumentException.class, () -> manager.workspaceFor("../escape"));
        assertThrows(IllegalArgumentException.class, () -> manager.resolvePath("run-1", ""));
        assertThrows(IllegalArgumentException.class, () -> manager.resolvePath("run-1", "../secret.txt"));
        assertThrows(IllegalArgumentException.class, () -> manager.resolvePath("run-1", "/etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> manager.resolvePath("run-1", "/workspace/../../etc/passwd"));
    }

    @Test
    void prunesOnlyInactiveExpiredWorkspaces() throws Exception {
        WorkspaceManager manager = new WorkspaceManager(tempDir.resolve("workspaces"));
        long now = 1_000_000_000L;

        Path active = manager.ensureWorkspace("run-active");
        Path activeFile = Files.writeString(active.resolve("a.txt"), "keep");
        Files.setLastModifiedTime(activeFile, FileTime.fromMillis(now - Duration.ofDays(30).toMillis()));
        Files.setLastModifiedTime(active, FileTime.fromMillis(now - Duration.ofDays(30).toMillis()));

        Path recent = manager.ensureWorkspace("run-recent");
        Path recentFile = Files.writeString(recent.resolve("r.txt"), "recent");
        Files.setLastModifiedTime(recentFile, FileTime.fromMillis(now - Duration.ofDays(2).toMillis()));

        Path expired = manager.ensureWorkspace("run-expired");
        Path expiredFile = Files.writeString(expired.resolve("old.txt"), "delete me");
        Files.setLastModifiedTime(expiredFile, FileTime.fromMillis(now - Duration.ofDays(10).toMillis()));
        Files.setLastModifiedTime(expired, FileTime.fromMillis(now - Duration.ofDays(10).toMillis()));

        int pruned = manager.pruneExpired(Set.of("run-active"), now, Duration.ofDays(7));

        assertEquals(1, pruned);
        assertTrue(Files.isDirectory(active));
        assertTrue(Files.isDirectory(recent));
        assertTrue(Files.notExists(expired));
    }

    @Test
    void aConversationWorkspaceIsItsOwnDirectoryUnderTheRoot() {
        Path root = tempDir.resolve("workspaces");
        WorkspaceManager manager = new WorkspaceManager(root);

        Path conversation = manager.ensureConversationWorkspace("conv-1");

        assertTrue(Files.isDirectory(conversation));
        assertEquals(root.toAbsolutePath().normalize().resolve("conversations").resolve("conv-1"), conversation);
        assertEquals(conversation.resolve("src/app.py"), manager.resolveConversationPath("conv-1", "/workspace/src/app.py"));
        assertEquals(conversation, manager.resolveConversationPath("conv-1", "/workspace"));
        assertThrows(IllegalArgumentException.class, () -> manager.workspaceForConversation("../escape"));
        assertThrows(IllegalArgumentException.class, () -> manager.resolveConversationPath("conv-1", "../secret.txt"));
    }

    @Test
    void prunesExpiredConversationWorkspacesButKeepsTheConversationsDirectory() throws Exception {
        Path root = tempDir.resolve("workspaces");
        WorkspaceManager manager = new WorkspaceManager(root);
        long now = 1_000_000_000L;
        long stale = now - Duration.ofDays(30).toMillis();

        Path active = manager.ensureConversationWorkspace("conv-active");
        Files.setLastModifiedTime(active, FileTime.fromMillis(stale));

        Path expired = manager.ensureConversationWorkspace("conv-expired");
        Path expiredFile = Files.writeString(expired.resolve("old.txt"), "delete me");
        Files.setLastModifiedTime(expiredFile, FileTime.fromMillis(stale));
        Files.setLastModifiedTime(expired, FileTime.fromMillis(stale));

        Files.setLastModifiedTime(manager.conversationRoot(), FileTime.fromMillis(stale));

        int pruned = manager.pruneExpired(Set.of("conv-active"), now, Duration.ofDays(7));

        assertEquals(1, pruned);
        assertTrue(Files.isDirectory(active));
        assertTrue(Files.notExists(expired));
        assertTrue(Files.isDirectory(manager.conversationRoot()),
                "the directory that holds every conversation must never be pruned as if it were one");
    }

    @Test
    void rejectsSymlinkPointingOutsideWorkspace() throws Exception {
        WorkspaceManager manager = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = manager.ensureWorkspace("run-sym");
        Path outside = Files.writeString(tempDir.resolve("outside.txt"), "secret");
        Path link = ws.resolve("leak.txt");

        try {
            Files.createSymbolicLink(link, outside);
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "OS does not permit creating symlinks without elevation: " + e.getMessage());
        }

        assertThrows(IllegalArgumentException.class, () -> manager.resolvePath("run-sym", "leak.txt"));
    }
}

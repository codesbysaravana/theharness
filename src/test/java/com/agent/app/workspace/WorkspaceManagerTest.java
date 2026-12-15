package com.agent.app.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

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

package com.agent.app.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceFileToolsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void writeReadAndEditWorkDirectlyOnHostVolumeWithoutContainers() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir);
        ToolRegistry registry = new ToolRegistry();
        WorkspaceFileTools.registerAll(registry, workspaces);

        Tool write = registry.get("write_file");
        Tool read = registry.get("read_file");
        Tool edit = registry.get("edit_file");

        Tool.Context ctx = new Tool.Context("run-host", workspaces.ensureWorkspace("run-host"));

        String writeOut = write.handler().apply(ctx, mapper.createObjectNode()
                .put("path", "pkg/math.py")
                .put("content", "def add(a, b):\n    return a - b\n"));
        assertTrue(writeOut.startsWith("Wrote "));

        String readOut = read.handler().apply(ctx, mapper.createObjectNode()
                .put("path", "/workspace/pkg/math.py"));
        assertEquals("1: def add(a, b):\n2:     return a - b\n", readOut);

        String editOut = edit.handler().apply(ctx, mapper.createObjectNode()
                .put("path", "pkg/math.py")
                .put("target", "return a - b")
                .put("replacement", "return a + b"));
        assertEquals("Edited pkg/math.py", editOut);

        String ranged = read.handler().apply(ctx, mapper.createObjectNode()
                .put("path", "pkg/math.py")
                .put("start_line", 2)
                .put("end_line", 2));
        assertEquals("2:     return a + b\n", ranged);
        assertEquals("def add(a, b):\n    return a + b\n",
                Files.readString(workspaces.workspaceFor("run-host").resolve("pkg/math.py")));
    }

    @Test
    void rejectsTraversalAmbiguousEditAndBinaryReads() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir);
        ToolRegistry registry = new ToolRegistry();
        WorkspaceFileTools.registerAll(registry, workspaces);

        Path ws = workspaces.ensureWorkspace("run-safe");
        Files.writeString(ws.resolve("dup.txt"), "x\nx\n");
        Files.write(ws.resolve("bin.dat"), new byte[]{1, 2, 0, 3});

        Tool.Context ctx = new Tool.Context("run-safe", ws);

        String traversal = registry.get("read_file").handler().apply(ctx,
                mapper.createObjectNode().put("path", "../escape.txt"));
        assertTrue(traversal.contains("escapes workspace"));

        String binary = registry.get("read_file").handler().apply(ctx,
                mapper.createObjectNode().put("path", "bin.dat"));
        assertTrue(binary.contains("binary file"));

        String ambiguous = registry.get("edit_file").handler().apply(ctx,
                mapper.createObjectNode().put("path", "dup.txt").put("target", "x").put("replacement", "y"));
        assertTrue(ambiguous.contains("multiple times"));

        String missing = registry.get("edit_file").handler().apply(ctx,
                mapper.createObjectNode().put("path", "dup.txt").put("target", "nope").put("replacement", "y"));
        assertTrue(missing.contains("not found"));
        assertFalse(Files.exists(tempDir.resolve("escape.txt")));
    }
}

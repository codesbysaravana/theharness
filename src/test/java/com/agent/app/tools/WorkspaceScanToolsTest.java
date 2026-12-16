package com.agent.app.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceScanToolsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void listsFilesAndDirectoriesSortedAndSkipsBuildOutput() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-list");
        Files.createDirectories(ws.resolve("src/util"));
        Files.writeString(ws.resolve("README.md"), "# hi");
        Files.writeString(ws.resolve("src/Main.java"), "class Main {}");
        Files.writeString(ws.resolve("src/util/Util.java"), "class Util {}");
        Files.createDirectories(ws.resolve("node_modules/pkg"));
        Files.writeString(ws.resolve("node_modules/pkg/index.js"), "module.exports = 1;");
        Files.createDirectories(ws.resolve("target/classes"));
        Files.writeString(ws.resolve("target/classes/Main.class"), "not really a class");
        Files.createDirectories(ws.resolve(".git"));
        Files.writeString(ws.resolve(".git/config"), "[core]");

        String out = listTool(workspaces).handler().apply(
                new Tool.Context("run-list", ws), mapper.createObjectNode());

        List<String> lines = out.lines().toList();
        assertTrue(lines.contains("README.md"), out);
        assertTrue(lines.contains("src/"), out);
        assertTrue(lines.contains("src/Main.java"), out);
        assertTrue(lines.contains("src/util/"), out);
        assertTrue(lines.contains("src/util/Util.java"), out);
        assertEquals(List.of("README.md", "src/", "src/Main.java", "src/util/", "src/util/Util.java"), lines,
                "the list is sorted and holds nothing else: " + out);
    }

    @Test
    void walksFromThePathItIsGivenAndShowsPathsRelativeToIt() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-sub");
        Files.createDirectories(ws.resolve("src/util"));
        Files.writeString(ws.resolve("src/Main.java"), "class Main {}");
        Files.writeString(ws.resolve("src/util/Util.java"), "class Util {}");

        String out = listTool(workspaces).handler().apply(
                new Tool.Context("run-sub", ws),
                mapper.createObjectNode().put("path", "/workspace/src"));

        assertEquals(List.of("Main.java", "util/", "util/Util.java"), out.lines().toList());
    }

    @Test
    void globFiltersTheListingAndABareSuffixCountsAsOne() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-glob");
        Files.createDirectories(ws.resolve("src/util"));
        Files.writeString(ws.resolve("README.md"), "# hi");
        Files.writeString(ws.resolve("src/Main.java"), "class Main {}");
        Files.writeString(ws.resolve("src/util/Util.java"), "class Util {}");
        Files.writeString(ws.resolve("src/util/notes.txt"), "notes");
        Tool tool = listTool(workspaces);
        Tool.Context ctx = new Tool.Context("run-glob", ws);

        assertEquals(List.of("src/Main.java", "src/util/Util.java"),
                tool.handler().apply(ctx, mapper.createObjectNode().put("glob", "*.java")).lines().toList());
        assertEquals(List.of("src/Main.java", "src/util/Util.java"),
                tool.handler().apply(ctx, mapper.createObjectNode().put("glob", "java")).lines().toList());
        assertEquals(List.of("src/Main.java"),
                tool.handler().apply(ctx, mapper.createObjectNode().put("glob", "src/*.java")).lines().toList(),
                "a glob with a slash is matched against the whole relative path");
        assertEquals(List.of("src/util/notes.txt"),
                tool.handler().apply(ctx, mapper.createObjectNode().put("glob", ".txt")).lines().toList());
    }

    @Test
    void maxDepthStopsTheWalkAndTheDefaultStillReachesAFewLevels() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-depth");
        Files.createDirectories(ws.resolve("a/b/c/d/e/f/g/h/i/j"));
        Files.writeString(ws.resolve("a/b/c/d/e/f/g/h/i/j/deep.txt"), "deep");
        Files.writeString(ws.resolve("a/shallow.txt"), "shallow");
        Tool tool = listTool(workspaces);
        Tool.Context ctx = new Tool.Context("run-depth", ws);

        String shallow = tool.handler().apply(ctx, mapper.createObjectNode().put("max_depth", 1));
        assertTrue(shallow.contains("a/"), shallow);
        assertFalse(shallow.contains("a/shallow.txt"), "depth 1 is the directory itself and its children: " + shallow);

        String deep = tool.handler().apply(ctx, mapper.createObjectNode().put("glob", "*.txt"));
        assertTrue(deep.contains("a/shallow.txt"), deep);
        assertFalse(deep.contains("deep.txt"), "ten levels down is past the default depth: " + deep);

        String deeper = tool.handler().apply(ctx,
                mapper.createObjectNode().put("glob", "*.txt").put("max_depth", 20));
        assertTrue(deeper.contains("a/b/c/d/e/f/g/h/i/j/deep.txt"), deeper);
    }

    @Test
    void capsTheListAndSaysItWasCut() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-cap");
        for (int i = 0; i < 10; i++) {
            Files.writeString(ws.resolve("file" + i + ".txt"), "x");
        }

        String out = listTool(workspaces).handler().apply(
                new Tool.Context("run-cap", ws),
                mapper.createObjectNode().put("max_entries", 3));

        List<String> lines = out.lines().toList();
        assertEquals(4, lines.size(), out);
        assertEquals(List.of("file0.txt", "file1.txt", "file2.txt"), lines.subList(0, 3));
        assertTrue(lines.get(3).startsWith("...[truncated at 3 entries"), out);
    }

    @Test
    void refusesAPathOutsideTheWorkspaceAndReportsAMissingOne() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-safe");
        Files.writeString(ws.resolve("inside.txt"), "x");
        Tool tool = listTool(workspaces);
        Tool.Context ctx = new Tool.Context("run-safe", ws);

        String traversal = tool.handler().apply(ctx, mapper.createObjectNode().put("path", "../escape"));
        assertTrue(traversal.startsWith("Error:"), traversal);
        assertTrue(traversal.contains("escapes workspace"), traversal);

        String absolute = tool.handler().apply(ctx, mapper.createObjectNode().put("path", "/etc"));
        assertTrue(absolute.startsWith("Error:"), absolute);
        assertTrue(absolute.contains("Absolute path outside workspace"), absolute);

        String missing = tool.handler().apply(ctx, mapper.createObjectNode().put("path", "nope"));
        assertTrue(missing.contains("directory not found in the workspace: nope"), missing);

        String file = tool.handler().apply(ctx, mapper.createObjectNode().put("path", "inside.txt"));
        assertTrue(file.contains("not a directory: inside.txt"), file);

        String nothing = tool.handler().apply(ctx, mapper.createObjectNode().put("glob", "*.kt"));
        assertTrue(nothing.startsWith("No files under . match '*.kt'"), nothing);
    }

    @Test
    void toolIsRegisteredWithAReadOnlySchema() {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        ToolRegistry registry = new ToolRegistry();
        WorkspaceScanTools.registerAll(registry, workspaces);

        Tool tool = registry.get(WorkspaceScanTools.LIST_TOOL);
        assertEquals("list_files", tool.name());
        assertTrue(tool.description().contains("Skips version control and build output"), tool.description());
        ObjectNode parameters = tool.parameters();
        assertEquals("object", parameters.path("type").asText());
        assertTrue(parameters.path("properties").has("glob"), "the filter is documented for the model");
        assertEquals(0, parameters.path("required").size(), "every argument has a default");
    }

    private Tool listTool(WorkspaceManager workspaces) {
        ToolRegistry registry = new ToolRegistry();
        WorkspaceScanTools.registerAll(registry, workspaces);
        return registry.get(WorkspaceScanTools.LIST_TOOL);
    }
}

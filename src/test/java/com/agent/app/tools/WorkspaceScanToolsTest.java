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


    @Test
    void searchFindsALiteralAndReportsTheFileAndLine() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-search");
        Files.createDirectories(ws.resolve("src"));
        Files.writeString(ws.resolve("src/Main.java"), "class Main {\n    // TODO: wire the loop\n}\n");
        Files.writeString(ws.resolve("README.md"), "# nothing to see\n");

        String out = searchTool(workspaces).handler().apply(
                new Tool.Context("run-search", ws), mapper.createObjectNode().put("query", "TODO"));

        assertEquals("src/Main.java:2:     // TODO: wire the loop", out, "one line, path:line: text");
    }

    @Test
    void searchIsLiteralUnlessRegexIsAskedFor() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-regex");
        Files.writeString(ws.resolve("a.txt"), "value = 1\nvalue2 = 2\n");
        Tool tool = searchTool(workspaces);
        Tool.Context ctx = new Tool.Context("run-regex", ws);

        String literal = tool.handler().apply(ctx, mapper.createObjectNode().put("query", "value.2"));
        assertTrue(literal.startsWith("No matches for 'value.2'"), "a dot is a dot: " + literal);

        String regex = tool.handler().apply(ctx,
                mapper.createObjectNode().put("query", "value\\d? = 2").put("regex", true));
        assertEquals("a.txt:2: value2 = 2", regex, regex);
    }

    @Test
    void searchIsCaseSensitiveUnlessToldOtherwise() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-case");
        Files.writeString(ws.resolve("a.txt"), "Todo here\n");
        Tool tool = searchTool(workspaces);
        Tool.Context ctx = new Tool.Context("run-case", ws);

        assertTrue(tool.handler().apply(ctx, mapper.createObjectNode().put("query", "TODO"))
                .startsWith("No matches"), "case-sensitive by default");

        String insensitive = tool.handler().apply(ctx,
                mapper.createObjectNode().put("query", "TODO").put("case_sensitive", false));
        assertEquals("a.txt:1: Todo here", insensitive, insensitive);
    }

    @Test
    void searchSkipsBinaryFilesBuildOutputAndHonoursAGlob() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-skip");
        // b.txt is written first, so a result in the order the directory happens to hold these files
        // is not a result in the order this asserts: only sorting on the path gives a.java first.
        Files.writeString(ws.resolve("b.txt"), "needle\n");
        Files.writeString(ws.resolve("a.java"), "needle\n");
        Files.createDirectories(ws.resolve("node_modules/pkg"));
        Files.writeString(ws.resolve("node_modules/pkg/index.js"), "needle\n");
        Files.createDirectories(ws.resolve("target"));
        Files.writeString(ws.resolve("target/out.txt"), "needle\n");
        Files.write(ws.resolve("blob.bin"), new byte[]{'n', 'e', 'e', 'd', 'l', 'e', 0, 1});
        Tool tool = searchTool(workspaces);
        Tool.Context ctx = new Tool.Context("run-skip", ws);

        String all = tool.handler().apply(ctx, mapper.createObjectNode().put("query", "needle"));
        assertEquals(List.of("a.java:1: needle", "b.txt:1: needle"), all.lines().toList(), all);

        String filtered = tool.handler().apply(ctx,
                mapper.createObjectNode().put("query", "needle").put("glob", "*.java"));
        assertEquals("a.java:1: needle", filtered);
    }

    @Test
    void searchAnswersInPathOrderWhateverOrderTheFilesWereMadeIn() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-order");
        Files.createDirectories(ws.resolve("src"));
        Files.writeString(ws.resolve("src/zeta.java"), "needle\n");
        Files.writeString(ws.resolve("middle.txt"), "needle\n");
        Files.writeString(ws.resolve("src/alpha.java"), "needle\nneedle again\n");
        Files.writeString(ws.resolve("another.txt"), "needle\n");

        String out = searchTool(workspaces).handler().apply(
                new Tool.Context("run-order", ws), mapper.createObjectNode().put("query", "needle"));

        assertEquals(List.of(
                "another.txt:1: needle",
                "middle.txt:1: needle",
                "src/alpha.java:1: needle",
                "src/alpha.java:2: needle again",
                "src/zeta.java:1: needle"), out.lines().toList(), out);
    }

    @Test
    void searchCapsTheResultsAndSaysItWasCut() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-capsearch");
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            body.append("needle ").append(i).append('\n');
        }
        Files.writeString(ws.resolve("many.txt"), body.toString());

        String out = searchTool(workspaces).handler().apply(
                new Tool.Context("run-capsearch", ws),
                mapper.createObjectNode().put("query", "needle").put("max_results", 5));

        List<String> lines = out.lines().toList();
        assertEquals(6, lines.size(), out);
        assertEquals("many.txt:5: needle 4", lines.get(4));
        assertTrue(lines.get(5).startsWith("...[truncated at 5 matches"), out);
    }

    @Test
    void searchRefusesAPathOutsideTheWorkspaceAndReportsABadRegex() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-searchsafe");
        Files.writeString(ws.resolve("a.txt"), "text\n");
        Tool tool = searchTool(workspaces);
        Tool.Context ctx = new Tool.Context("run-searchsafe", ws);

        String escape = tool.handler().apply(ctx,
                mapper.createObjectNode().put("query", "text").put("path", "../outside"));
        assertTrue(escape.startsWith("Error:"), escape);
        assertTrue(escape.contains("escapes workspace"), escape);

        String badRegex = tool.handler().apply(ctx,
                mapper.createObjectNode().put("query", "a(").put("regex", true));
        assertTrue(badRegex.startsWith("Error: invalid regex:"), badRegex);

        String empty = tool.handler().apply(ctx, mapper.createObjectNode().put("query", ""));
        assertTrue(empty.contains("'query' must not be empty"), empty);
    }

    @Test
    void searchToolSaysPlainlyThatItIsLiteralByDefault() {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        ToolRegistry registry = new ToolRegistry();
        WorkspaceScanTools.registerAll(registry, workspaces);

        Tool tool = registry.get(WorkspaceScanTools.SEARCH_TOOL);
        assertTrue(tool.description().contains("literal substring by default"), tool.description());
        assertEquals("string", tool.parameters().path("properties").path("query").path("type").asText());
    }

    private Tool searchTool(WorkspaceManager workspaces) {
        ToolRegistry registry = new ToolRegistry();
        WorkspaceScanTools.registerAll(registry, workspaces);
        return registry.get(WorkspaceScanTools.SEARCH_TOOL);
    }

    private Tool listTool(WorkspaceManager workspaces) {
        ToolRegistry registry = new ToolRegistry();
        WorkspaceScanTools.registerAll(registry, workspaces);
        return registry.get(WorkspaceScanTools.LIST_TOOL);
    }
}

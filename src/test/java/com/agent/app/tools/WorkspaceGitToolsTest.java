package com.agent.app.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.agent.app.tools.SandboxExecutor.ExecutionResult;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceGitToolsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void commitsWhatIsStagedAsSaravanaAndNeverAsAnAgent() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-commit");
        git(ws, "init", "-q", "-b", "main");
        Files.writeString(ws.resolve("a.txt"), "one\n");
        git(ws, "add", "a.txt");

        String out = commitTool(workspaces).handler().apply(
                new Tool.Context("run-commit", ws),
                mapper.createObjectNode().put("message", "wrote the first file"));

        assertTrue(out.startsWith("Committed "), out);
        assertTrue(out.contains(" on main (1 file): wrote the first file"), out);
        assertTrue(out.endsWith(". Nothing was pushed."), out);

        assertEquals("Saravana Priyan|c.saravanapriyan@gmail.com|Saravana Priyan|c.saravanapriyan@gmail.com|wrote the first file",
                git(ws, "log", "-1", "--format=%an|%ae|%cn|%ce|%s").trim(),
                "author and committer are the person the workspace belongs to");
        assertEquals("", git(ws, "status", "--porcelain").trim(), "the working tree is clean after the commit");
    }

    @Test
    void stagesThePathsItIsGivenAndNothingElse() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-stage");
        git(ws, "init", "-q", "-b", "main");
        Files.writeString(ws.resolve("a.txt"), "one\n");
        Files.writeString(ws.resolve("b.txt"), "one\n");
        git(ws, "add", "a.txt", "b.txt");
        git(ws, "commit", "-q", "-m", "both");
        Files.writeString(ws.resolve("a.txt"), "two\n");
        Files.writeString(ws.resolve("b.txt"), "two\n");

        ObjectNode stageArgs = mapper.createObjectNode().put("message", "changed b only");
        stageArgs.putArray("paths").add("b.txt");
        String out = commitTool(workspaces).handler().apply(new Tool.Context("run-stage", ws), stageArgs);

        assertTrue(out.contains("(1 file): changed b only"), out);
        assertEquals("b.txt", git(ws, "show", "--name-only", "--format=", "HEAD").trim(), out);
        assertEquals("M a.txt", git(ws, "status", "--porcelain").trim(), "a.txt stays unstaged");
    }

    @Test
    void refusesWhenNothingIsStaged() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-nothing");
        git(ws, "init", "-q", "-b", "main");
        Files.writeString(ws.resolve("a.txt"), "one\n");
        git(ws, "add", "a.txt");
        git(ws, "commit", "-q", "-m", "first");
        Files.writeString(ws.resolve("a.txt"), "two\n");
        int before = Integer.parseInt(git(ws, "rev-list", "--count", "HEAD").trim());

        String out = commitTool(workspaces).handler().apply(
                new Tool.Context("run-nothing", ws),
                mapper.createObjectNode().put("message", "should not happen"));

        assertTrue(out.startsWith("Error: nothing is staged"), out);
        assertTrue(out.contains("pass paths"), out);
        assertEquals(before, Integer.parseInt(git(ws, "rev-list", "--count", "HEAD").trim()),
                "no commit was made");
    }

    @Test
    void refusesAWorkspaceThatIsNotARepositoryAndARepositoryAboveIt() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager plain = new WorkspaceManager(tempDir.resolve("plain"));
        Path plainWorkspace = plain.ensureWorkspace("run-plain");

        String noRepo = commitTool(plain).handler().apply(
                new Tool.Context("run-plain", plainWorkspace),
                mapper.createObjectNode().put("message", "nope"));
        assertTrue(noRepo.startsWith("Error: no git repository at ."), noRepo);

        Path outer = tempDir.resolve("outer");
        git(tempDir, "init", "-q", "-b", "main", "outer");
        WorkspaceManager nested = new WorkspaceManager(outer.resolve("workspaces"));
        Path nestedWorkspace = nested.ensureWorkspace("run-nested");

        String above = commitTool(nested).handler().apply(
                new Tool.Context("run-nested", nestedWorkspace),
                mapper.createObjectNode().put("message", "nope"));
        assertTrue(above.startsWith("Error: the repository at "), above);
        assertTrue(above.contains("is outside the workspace, so it is refused"), above);
    }

    @Test
    void refusesPathsThatLeaveTheRepositoryOrTheWorkspace() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-paths");
        git(ws, "init", "-q", "-b", "main");
        Tool tool = commitTool(workspaces);
        Tool.Context ctx = new Tool.Context("run-paths", ws);

        ObjectNode absoluteArgs = mapper.createObjectNode().put("message", "x");
        absoluteArgs.putArray("paths").add("/etc/passwd");
        String absolute = tool.handler().apply(ctx, absoluteArgs);
        assertTrue(absolute.contains("paths must be relative to the repository, not absolute"), absolute);

        ObjectNode traversalArgs = mapper.createObjectNode().put("message", "x");
        traversalArgs.putArray("paths").add("../elsewhere");
        String traversal = tool.handler().apply(ctx, traversalArgs);
        assertTrue(traversal.contains("a path that leaves the repository is refused"), traversal);

        String workspaceEscape = tool.handler().apply(ctx, mapper.createObjectNode()
                .put("message", "x").put("path", "../outside"));
        assertTrue(workspaceEscape.startsWith("Error:"), workspaceEscape);
        assertTrue(workspaceEscape.contains("escapes workspace"), workspaceEscape);
    }

    @Test
    void theCommitCarriesTheMessageOnTheCommandLineAndNeverPushes() throws Exception {
        List<List<String>> commands = new ArrayList<>();
        List<Map<String, String>> environments = new ArrayList<>();
        WorkspaceGitTools.GitRunner runner = (command, environment, timeout) -> {
            commands.add(command);
            environments.add(environment);
            String joined = String.join(" ", command);
            if (joined.contains("--show-toplevel")) {
                return new ExecutionResult(0, tempDir.resolve("repo") + "\n", false);
            }
            if (joined.contains("diff --cached --name-only")) {
                return new ExecutionResult(0, "src/Main.java\n", false);
            }
            if (joined.contains("commit")) {
                return new ExecutionResult(0, "[main 1a2b3c4] a message\n 1 file changed\n", false);
            }
            if (joined.contains("rev-parse --short")) {
                return new ExecutionResult(0, "1a2b3c4\n", false);
            }
            if (joined.contains("rev-parse --abbrev-ref")) {
                return new ExecutionResult(0, "main\n", false);
            }
            return new ExecutionResult(0, "", false);
        };
        WorkspaceManager workspaces = new WorkspaceManager(tempDir);
        Path workspace = tempDir.resolve("repo");
        Files.createDirectories(workspace);
        Tool tool = WorkspaceGitTools.createAll(workspaces, runner).get(0);

        String out = tool.handler().apply(new Tool.Context("run-fake", workspace),
                mapper.createObjectNode().put("message", "a message\n\nand a body"));

        assertTrue(out.startsWith("Committed 1a2b3c4 on main (1 file): a message"), out);
        List<String> commit = commands.stream()
                .filter(command -> command.contains("commit"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no commit command: " + commands));
        assertTrue(commit.contains("user.name=" + WorkspaceGitTools.AUTHOR_NAME), commit.toString());
        assertTrue(commit.contains("user.email=" + WorkspaceGitTools.AUTHOR_EMAIL), commit.toString());
        assertTrue(commit.contains("--no-verify"), "repo hooks do not run for a commit made by a run");
        assertEquals("-F", commit.get(commit.size() - 2), "the message goes through a file, not a shell argument");
        assertTrue(environments.get(0).get("GIT_AUTHOR_NAME").equals(WorkspaceGitTools.AUTHOR_NAME));
        assertEquals(WorkspaceGitTools.AUTHOR_EMAIL, environments.get(0).get("GIT_COMMITTER_EMAIL"));
        assertEquals("/dev/null", environments.get(0).get("GIT_CONFIG_GLOBAL"), "the host's git config stays out");
        assertTrue(commands.stream().noneMatch(command -> command.contains("push")), "nothing here pushes: " + commands);
    }

    @Test
    void reportsAFailedCommitAsAFailure() throws Exception {
        WorkspaceGitTools.GitRunner runner = (command, environment, timeout) -> {
            String joined = String.join(" ", command);
            if (joined.contains("--show-toplevel")) {
                return new ExecutionResult(0, tempDir.resolve("repo") + "\n", false);
            }
            if (joined.contains("diff --cached --name-only")) {
                return new ExecutionResult(0, "a.txt\n", false);
            }
            if (joined.contains("commit")) {
                return new ExecutionResult(1, "fatal: empty ident name not allowed\n", false);
            }
            return new ExecutionResult(0, "", false);
        };
        WorkspaceManager workspaces = new WorkspaceManager(tempDir);
        Path workspace = tempDir.resolve("repo");
        Files.createDirectories(workspace);
        Tool tool = WorkspaceGitTools.createAll(workspaces, runner).get(0);

        String out = tool.handler().apply(new Tool.Context("run-fail", workspace),
                mapper.createObjectNode().put("message", "a message"));

        assertTrue(out.startsWith("Error: git commit failed (exit 1)"), out);
        assertTrue(out.contains("empty ident name not allowed"), out);
        assertTrue(tool.isFailure(out), "the run record shows this as a failed tool call");
    }

    private Tool commitTool(WorkspaceManager workspaces) {
        ToolRegistry registry = new ToolRegistry();
        WorkspaceGitTools.registerAll(registry, workspaces);
        return registry.get(WorkspaceGitTools.COMMIT_TOOL);
    }

    /** Runs git in {@code dir} with a fixed identity, and fails the test when it does not exit 0. */
    private static String git(Path dir, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(
                "git", "-C", dir.toString(),
                "-c", "user.name=Test", "-c", "user.email=test@example.com",
                "-c", "commit.gpgsign=false", "-c", "init.defaultBranch=main"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "git did not finish: " + command);
        assertEquals(0, process.exitValue(), "git failed: " + String.join(" ", command) + "\n" + output);
        return output;
    }

    private static boolean gitAvailable() {
        try {
            Process process = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }
}

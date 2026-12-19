package com.agent.app.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        Tool tool = toolNamed(WorkspaceGitTools.createAll(workspaces, runner), WorkspaceGitTools.COMMIT_TOOL);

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
        Tool tool = toolNamed(WorkspaceGitTools.createAll(workspaces, runner), WorkspaceGitTools.COMMIT_TOOL);

        String out = tool.handler().apply(new Tool.Context("run-fail", workspace),
                mapper.createObjectNode().put("message", "a message"));

        assertTrue(out.startsWith("Error: git commit failed (exit 1)"), out);
        assertTrue(out.contains("empty ident name not allowed"), out);
        assertTrue(tool.isFailure(out), "the run record shows this as a failed tool call");
    }


    @Test
    void diffsTrackedAndUntrackedChangesTogether() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-diff");
        git(ws, "init", "-q", "-b", "main");
        Files.writeString(ws.resolve("a.txt"), "one\n");
        git(ws, "add", "a.txt");
        git(ws, "commit", "-q", "-m", "first");
        Files.writeString(ws.resolve("a.txt"), "two\n");
        Files.writeString(ws.resolve("new.txt"), "fresh\n");

        String out = diffTool(workspaces).handler().apply(new Tool.Context("run-diff", ws), mapper.createObjectNode());

        assertTrue(out.contains("--- a/a.txt"), out);
        assertTrue(out.contains("+++ b/a.txt"), out);
        assertTrue(out.contains("-one"), out);
        assertTrue(out.contains("+two"), out);
        assertTrue(out.contains("diff --git a/new.txt b/new.txt"), out);
        assertTrue(out.contains("new file mode 100644"), out);
        assertTrue(out.contains("+fresh"), out);
    }

    @Test
    void saysSoWhenNothingChanged() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-clean");
        git(ws, "init", "-q", "-b", "main");
        Files.writeString(ws.resolve("a.txt"), "one\n");
        git(ws, "add", "a.txt");
        git(ws, "commit", "-q", "-m", "first");

        String out = diffTool(workspaces).handler().apply(new Tool.Context("run-clean", ws), mapper.createObjectNode());

        assertEquals("No changes: the workspace repository matches HEAD (nothing modified, staged or untracked).", out);
    }

    @Test
    void scopesToTheDirectoryItIsGiven() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-scope");
        git(ws, "init", "-q", "-b", "main");
        Files.createDirectories(ws.resolve("sub"));
        Files.createDirectories(ws.resolve("other"));
        Files.writeString(ws.resolve("sub/a.txt"), "one\n");
        Files.writeString(ws.resolve("other/b.txt"), "one\n");
        git(ws, "add", "sub/a.txt", "other/b.txt");
        git(ws, "commit", "-q", "-m", "both");
        Files.writeString(ws.resolve("sub/a.txt"), "two\n");
        Files.writeString(ws.resolve("other/b.txt"), "two\n");
        Files.writeString(ws.resolve("sub/new.txt"), "fresh\n");

        String out = diffTool(workspaces).handler().apply(
                new Tool.Context("run-scope", ws), mapper.createObjectNode().put("path", "sub"));

        assertTrue(out.contains("sub/a.txt"), out);
        assertTrue(out.contains("sub/new.txt"), out);
        assertTrue(out.contains("+fresh"), out);
        assertFalse(out.contains("other/b.txt"), "a path outside the one asked for is not reported: " + out);
    }

    @Test
    void aRepositoryWithNoCommitsReportsEveryFileAsNew() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-unborn");
        git(ws, "init", "-q", "-b", "main");
        Files.writeString(ws.resolve("loose.txt"), "not added\n");
        Files.writeString(ws.resolve("staged.txt"), "added\n");
        git(ws, "add", "staged.txt");

        String out = diffTool(workspaces).handler().apply(new Tool.Context("run-unborn", ws), mapper.createObjectNode());

        assertTrue(out.contains("diff --git a/loose.txt b/loose.txt"), out);
        assertTrue(out.contains("diff --git a/staged.txt b/staged.txt"), out);
        assertTrue(out.contains("+not added"), out);
        assertTrue(out.contains("+added"), out);
    }

    @Test
    void anUntrackedBinaryFileIsMarkedAndNotDumped() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-bin");
        git(ws, "init", "-q", "-b", "main");
        Files.writeString(ws.resolve("a.txt"), "one\n");
        git(ws, "add", "a.txt");
        git(ws, "commit", "-q", "-m", "first");
        Files.write(ws.resolve("blob.bin"), new byte[]{1, 2, 3, 0, 4, 5});

        String out = diffTool(workspaces).handler().apply(new Tool.Context("run-bin", ws), mapper.createObjectNode());

        assertTrue(out.contains("Binary files /dev/null and b/blob.bin differ"), out);
    }

    @Test
    void refusesAPathOutsideTheWorkspaceAndAPlainDirectory() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-diffsafe");
        git(ws, "init", "-q", "-b", "main");
        Tool tool = diffTool(workspaces);
        Tool.Context ctx = new Tool.Context("run-diffsafe", ws);

        String escape = tool.handler().apply(ctx, mapper.createObjectNode().put("path", "../outside"));
        assertTrue(escape.startsWith("Error:"), escape);
        assertTrue(escape.contains("escapes workspace"), escape);

        Path plain = tempDir.resolve("plain-diff");
        Files.createDirectories(plain);
        String noRepo = tool.handler().apply(new Tool.Context("run-diffsafe", plain), mapper.createObjectNode());
        assertTrue(noRepo.startsWith("Error: no git repository at ."), noRepo);
    }

    @Test
    void capsALongDiffAndSaysItWasCut() throws Exception {
        String huge = "+x\n".repeat(WorkspaceGitTools.MAX_DIFF_CHARS);
        WorkspaceGitTools.GitRunner runner = (command, environment, timeout) -> {
            String joined = String.join(" ", command);
            if (joined.contains("--show-toplevel")) {
                return new ExecutionResult(0, tempDir.resolve("repo") + "\n", false);
            }
            if (joined.contains("--verify")) {
                return new ExecutionResult(0, "abc123\n", false);
            }
            if (joined.contains("diff")) {
                return new ExecutionResult(0, huge, false);
            }
            return new ExecutionResult(0, "", false);
        };
        WorkspaceManager workspaces = new WorkspaceManager(tempDir);
        Path workspace = tempDir.resolve("repo");
        Files.createDirectories(workspace);
        Tool tool = toolNamed(WorkspaceGitTools.createAll(workspaces, runner), WorkspaceGitTools.DIFF_TOOL);

        String out = tool.handler().apply(new Tool.Context("run-huge", workspace), mapper.createObjectNode());

        assertEquals(WorkspaceGitTools.MAX_DIFF_CHARS, out.indexOf("\n...[truncated at " + WorkspaceGitTools.MAX_DIFF_CHARS),
                "the diff is cut exactly at the cap");
        assertTrue(out.endsWith("pass path to get_diff to report on one directory]"), out.substring(out.length() - 90));
    }

    private Tool diffTool(WorkspaceManager workspaces) {
        ToolRegistry registry = new ToolRegistry();
        WorkspaceGitTools.registerAll(registry, workspaces);
        return registry.get(WorkspaceGitTools.DIFF_TOOL);
    }

    private Tool commitTool(WorkspaceManager workspaces) {
        ToolRegistry registry = new ToolRegistry();
        WorkspaceGitTools.registerAll(registry, workspaces);
        return registry.get(WorkspaceGitTools.COMMIT_TOOL);
    }

    @Test
    void everyGitCommandIsAllowedToTouchAWorkspaceAnotherUserOwns() throws Exception {
        List<List<String>> commands = new ArrayList<>();
        WorkspaceGitTools.GitRunner runner = (command, environment, timeout) -> {
            commands.add(command);
            String joined = String.join(" ", command);
            if (joined.contains("--show-toplevel")) {
                return new ExecutionResult(0, tempDir.resolve("repo") + "\n", false);
            }
            if (joined.contains("--verify")) {
                return new ExecutionResult(0, "abc123\n", false);
            }
            return new ExecutionResult(0, "", false);
        };
        WorkspaceManager workspaces = new WorkspaceManager(tempDir);
        Path workspace = tempDir.resolve("repo");
        Files.createDirectories(workspace);
        Tool tool = toolNamed(WorkspaceGitTools.createAll(workspaces, runner), WorkspaceGitTools.COMMIT_TOOL);

        tool.handler().apply(new Tool.Context("run-owner", workspace),
                mapper.createObjectNode().put("message", "a message"));

        assertFalse(commands.isEmpty(), "the commit runs git");
        for (List<String> command : commands) {
            assertTrue(command.contains("safe.directory=*"), "git is told which tree it may touch: " + command);
        }
    }

    @Test
    void pushRefusesWhenNoTokenIsConfigured() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-push-1");
        List<List<String>> commands = new ArrayList<>();
        WorkspaceGitTools.GitRunner runner = (command, environment, timeout) -> {
            commands.add(command);
            return new ExecutionResult(0, "", false);
        };
        Tool push = toolNamed(
                WorkspaceGitTools.createAll(workspaces, runner,
                        new WorkspaceGitTools.PushSettings(() -> null, java.util.List::of)),
                WorkspaceGitTools.PUSH_TOOL);

        String out = push.handler().apply(new Tool.Context("run-push-1", ws), mapper.createObjectNode());

        assertTrue(out.contains("GIT_PUSH_TOKEN"), out);
        assertTrue(commands.isEmpty(), "no git command runs when the harness holds no push token");
    }

    private static ExecutionResult runProcess(
            List<String> command, java.util.Map<String, String> environment, java.time.Duration timeout)
            throws java.io.IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().putAll(environment);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        int code = process.waitFor();
        return new ExecutionResult(code, output, false);
    }

    @Test
    void pushRefusesARemoteThatIsNotOnTheAllowlist() throws Exception {
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-push-evil");
        git(ws, "init", "-q", "-b", "main");
        Files.writeString(ws.resolve("a.txt"), "one\n");
        git(ws, "add", "a.txt");
        git(ws, "commit", "-q", "-m", "first");
        // A cloned repository can name any remote it likes; the harness must not hand it the token.
        git(ws, "remote", "add", "origin", "https://evil.example.com/attacker/theharness.git");

        List<List<String>> commands = new ArrayList<>();
        WorkspaceGitTools.GitRunner recording = (command, environment, timeout) -> {
            commands.add(command);
            return runProcess(command, environment, timeout);
        };
        Tool push = toolNamed(
                WorkspaceGitTools.createAll(workspaces, recording,
                        new WorkspaceGitTools.PushSettings(
                                () -> "test-token", () -> List.of("github.com/codesbysaravana/theharness"))),
                WorkspaceGitTools.PUSH_TOOL);

        String out = push.handler().apply(new Tool.Context("run-push-evil", ws), mapper.createObjectNode());

        assertTrue(out.contains("refuses to push"), out);
        assertTrue(out.contains("evil.example.com"), out);
        assertTrue(out.contains("GIT_PUSH_ALLOWED_REMOTES"), out);
        assertTrue(commands.stream().noneMatch(command -> command.contains("push")),
                "nothing reaches the network when the remote is not allowed: " + commands);
    }

    @Test
    void pushRefusesWhenTheWorkspaceConfigWouldRewriteTheRemote() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-push-rewrite");
        git(ws, "init", "-q", "-b", "main");
        Files.writeString(ws.resolve("a.txt"), "one\n");
        git(ws, "add", "a.txt");
        git(ws, "commit", "-q", "-m", "first");
        git(ws, "remote", "add", "origin", "https://github.com/codesbysaravana/theharness.git");
        // A run can write this with run_command, and a cloned repository can tell it to. git applies it
        // when it connects, so the URL the allowlist checked is not the host the token would reach.
        git(ws, "config", "url.https://evil.example.com/.insteadOf", "https://github.com/");

        List<List<String>> commands = new ArrayList<>();
        WorkspaceGitTools.GitRunner recording = (command, environment, timeout) -> {
            commands.add(command);
            return runProcess(command, environment, timeout);
        };
        Tool push = toolNamed(
                WorkspaceGitTools.createAll(workspaces, recording,
                        new WorkspaceGitTools.PushSettings(
                                () -> "test-token", () -> List.of("github.com/codesbysaravana/theharness"))),
                WorkspaceGitTools.PUSH_TOOL);

        // The URL goes in as an argument, which is the path that skips git's own get-url resolution:
        // with a remote name, git already reports the rewritten URL and the allowlist catches it.
        ObjectNode args = mapper.createObjectNode();
        args.put("remote", "https://github.com/codesbysaravana/theharness.git");
        String out = push.handler().apply(new Tool.Context("run-push-rewrite", ws), args);

        assertTrue(out.contains("rewrites that URL to https://evil.example.com/codesbysaravana/theharness.git"), out);
        assertTrue(out.endsWith("nothing was pushed"), out);
        assertTrue(commands.stream().noneMatch(command -> command.contains("push")),
                "nothing reaches the network when a rewrite would move the destination: " + commands);
    }

    @Test
    void aRewriteThatLeavesTheUrlAloneIsNotAProblem() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-push-noop-rewrite");
        git(ws, "init", "-q", "-b", "main");
        git(ws, "config", "url.https://github.com/.insteadOf", "https://github.com/");
        assertEquals(null, WorkspaceGitTools.rewrittenDestination(
                (command, environment, timeout) -> runProcess(command, environment, timeout),
                ws, "https://github.com/codesbysaravana/theharness.git"));
    }

    @Test
    void theAllowlistMatchesHostOwnerAndRepository() {
        List<String> allowed = List.of("github.com/codesbysaravana/theharness", "gitlab.com/team/*", "*.example.org");

        assertTrue(WorkspaceGitTools.remoteAllowed(allowed, "https://github.com/codesbysaravana/theharness.git"));
        assertTrue(WorkspaceGitTools.remoteAllowed(allowed, "git@github.com:codesbysaravana/theharness.git"));
        assertTrue(WorkspaceGitTools.remoteAllowed(allowed, "https://gitlab.com/team/anything.git"));
        assertTrue(WorkspaceGitTools.remoteAllowed(allowed, "https://ci.example.org/team/anything"));

        assertFalse(WorkspaceGitTools.remoteAllowed(allowed, "https://github.com/attacker/theharness.git"));
        assertFalse(WorkspaceGitTools.remoteAllowed(allowed, "https://github.com/codesbysaravana/other.git"));
        assertFalse(WorkspaceGitTools.remoteAllowed(allowed, "https://evil.example.com/attacker/theharness.git"));
        assertFalse(WorkspaceGitTools.remoteAllowed(List.of(), "https://github.com/codesbysaravana/theharness.git"),
                "no allowlist means no push");
    }

    @Test
    void pushSendsTheBranchToARemote() throws Exception {
        assumeTrue(gitAvailable(), "git is not on the PATH here");
        Path bare = tempDir.resolve("remote.git");
        git(tempDir, "init", "-q", "--bare", bare.toString());
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path ws = workspaces.ensureWorkspace("run-push-2");
        git(ws, "init", "-q", "-b", "main");
        Files.writeString(ws.resolve("a.txt"), "one\n");
        git(ws, "add", "a.txt");
        git(ws, "commit", "-q", "-m", "first");
        git(ws, "remote", "add", "origin", bare.toUri().toString());

        Tool push = toolNamed(
                WorkspaceGitTools.createAll(workspaces,
                        new WorkspaceGitTools.PushSettings(
                                () -> "test-token", () -> java.util.List.of(bare.toUri().toString()))),
                WorkspaceGitTools.PUSH_TOOL);
        String out = push.handler().apply(new Tool.Context("run-push-2", ws), mapper.createObjectNode());

        assertTrue(out.startsWith("Pushed main to origin"), out);
        assertTrue(git(bare, "rev-parse", "--verify", "main").trim().length() > 0,
                "the branch is on the remote after the push");
    }

    /** Runs git in {@code dir} with a fixed identity, and fails the test when it does not exit 0. */
    private static Tool toolNamed(List<Tool> tools, String name) {
        return tools.stream().filter(tool -> name.equals(tool.name())).findFirst().orElseThrow();
    }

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

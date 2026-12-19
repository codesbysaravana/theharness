package com.agent.app.tools;

import com.agent.app.config.Config;
import com.agent.app.tools.SandboxExecutor.ExecutionResult;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.concurrent.TimeUnit;

/**
 * The git tools that run on the harness host against the repository inside the run workspace:
 * {@code git_commit} turns what the run staged into one commit, {@code get_diff} shows what the run
 * changed, and {@code git_push} sends a branch to a remote. All three stay inside the workspace.
 * {@code git_push} is the only one that leaves the host: it uses the token the harness is configured
 * with ({@code GIT_PUSH_TOKEN}), refuses when there is none, and hands the token to git through a
 * temporary askpass helper so it never appears on a command line or in a remote URL.
 *
 * <p>The commit is always attributed to {@value #AUTHOR_NAME} &lt;{@value #AUTHOR_EMAIL}&gt;, set on
 * the command line rather than read from whatever git configuration the host happens to have, so a
 * commit made by a run never shows up under an agent's name.
 */
public final class WorkspaceGitTools {

    public static final String COMMIT_TOOL = "git_commit";
    public static final String DIFF_TOOL = "get_diff";
    public static final String PUSH_TOOL = "git_push";

    /** Who a commit made by a run belongs to, whatever the host's git config says. */
    public static final String AUTHOR_NAME = "Saravana Priyan";
    public static final String AUTHOR_EMAIL = "c.saravanapriyan@gmail.com";

    static final Duration GIT_TIMEOUT = Duration.ofSeconds(60);
    static final int MAX_GIT_OUTPUT_CHARS = 8_000;
    static final int MAX_DIFF_CHARS = 60_000;
    static final long MAX_UNTRACKED_FILE_BYTES = 200_000L;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private WorkspaceGitTools() {}

    /** Runs one git command with the environment the tool hands it. */
    @FunctionalInterface
    interface GitRunner {
        ExecutionResult run(List<String> command, Map<String, String> environment, Duration timeout)
                throws IOException, InterruptedException;
    }

    /**
     * What {@code git_push} is allowed to do: the token it pushes with, and the remotes it may push to.
     * They travel together because a token without an allowlist is the leak the allowlist exists to stop.
     */
    record PushSettings(Supplier<String> tokenSource, Supplier<java.util.List<String>> allowedSource) {
        static PushSettings fromConfig() {
            return new PushSettings(Config::getGitPushToken, Config::getGitPushAllowedRemotes);
        }

        String token() {
            return tokenSource == null ? null : tokenSource.get();
        }

        java.util.List<String> allowedRemotes() {
            java.util.List<String> allowed = allowedSource == null ? null : allowedSource.get();
            return allowed == null ? java.util.List.of() : allowed;
        }
    }

    public static List<Tool> createAll(WorkspaceManager workspaces) {
        return createAll(workspaces, WorkspaceGitTools::runGit, PushSettings.fromConfig());
    }

    static List<Tool> createAll(WorkspaceManager workspaces, PushSettings pushSettings) {
        return createAll(workspaces, WorkspaceGitTools::runGit, pushSettings);
    }

    static List<Tool> createAll(WorkspaceManager workspaces, GitRunner runner) {
        return createAll(workspaces, runner, PushSettings.fromConfig());
    }

    static List<Tool> createAll(WorkspaceManager workspaces, GitRunner runner, PushSettings pushSettings) {
        Objects.requireNonNull(workspaces, "workspaces must not be null");
        Objects.requireNonNull(runner, "runner must not be null");
        return List.of(
                commitTool(workspaces, runner),
                pushTool(workspaces, runner, pushSettings),
                diffTool(workspaces, runner)
        );
    }

    public static void registerAll(ToolRegistry registry, WorkspaceManager workspaces) {
        for (Tool tool : createAll(workspaces)) {
            registry.register(tool);
        }
    }

    private static Tool pushTool(WorkspaceManager workspaces, GitRunner runner, PushSettings pushSettings) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("remote")
                .put("type", "string")
                .put("description", "Remote to push to. Defaults to origin.");
        props.putObject("branch")
                .put("type", "string")
                .put("description", "Branch to push. Defaults to the branch the workspace has checked out.");
        props.putObject("path")
                .put("type", "string")
                .put("description", "A directory inside the workspace that sits in the repository to push. "
                        + "Defaults to the workspace root.");
        schema.put("additionalProperties", false);

        return new Tool(
                PUSH_TOOL,
                "Pushes one branch of the workspace repository to a remote, using the push token the harness "
                        + "is configured with. Use it only for a branch the user asked to publish, to the remote "
                        + "they named. Refuses when no token is configured, so a run cannot reach a remote the "
                        + "harness has no credential for. The token is handed to git through a temporary askpass "
                        + "helper: never on the command line, never in the remote URL, and removed after the push.",
                schema,
                (ctx, args) -> handlePush(workspaces, runner, pushSettings, ctx, args)
        );
    }

    static String handlePush(
            WorkspaceManager workspaces,
            GitRunner runner,
            PushSettings pushSettings,
            Tool.Context ctx,
            JsonNode args
    ) {
        String token = pushSettings == null ? null : pushSettings.token();
        if (token == null || token.isBlank()) {
            return "Error: git_push needs GIT_PUSH_TOKEN set in the harness environment, and it is not set; "
                    + "nothing was pushed";
        }

        Path repo;
        try {
            repo = repositoryRoot(workspaces, runner, ctx, args);
        } catch (RuntimeException e) {
            return "Error: " + e.getMessage();
        }

        String remote = args.path("remote").asText("").trim();
        if (remote.isEmpty()) {
            remote = "origin";
        }
        String branch = args.path("branch").asText("").trim();
        if (branch.isEmpty()) {
            ExecutionResult head = run(runner, List.of("git", "-C", repo.toString(), "rev-parse", "--abbrev-ref", "HEAD"));
            if (head.exitCode() != 0) {
                return "Error: could not tell which branch to push: " + firstLine(head.output());
            }
            branch = head.output().trim();
        }

        String remoteUrl;
        try {
            remoteUrl = resolveRemoteUrl(runner, repo, remote);
        } catch (RuntimeException e) {
            return "Error: " + e.getMessage() + "; nothing was pushed";
        }
        String rewrittenTo = rewrittenDestination(runner, repo, remoteUrl);
        if (rewrittenTo != null) {
            return "Error: git_push refuses to push to " + remoteUrl + ": this repository's git config "
                    + "rewrites that URL to " + rewrittenTo + ", so the check above would not be the host "
                    + "the token reaches. Remove the url.*.insteadOf entry and try again; nothing was pushed";
        }
        if (!remoteAllowed(pushSettings.allowedRemotes(), remoteUrl)) {
            return "Error: git_push refuses to push to " + remoteUrl + ": that remote is not on "
                    + "GIT_PUSH_ALLOWED_REMOTES, so the harness will not hand its push token to it. "
                    + "Allowed: " + describeAllowed(pushSettings.allowedRemotes()) + "; nothing was pushed";
        }

        Path askpass = null;
        try {
            askpass = Files.createTempFile("theharness-askpass-", ".sh");
            Files.writeString(askpass,
                    "#!/bin/sh\n"
                            + "case \"$1\" in\n"
                            + "  Username*) echo x-access-token ;;\n"
                            + "  *) printf '%s' \"$GIT_PUSH_SECRET\" ;;\n"
                            + "esac\n",
                    StandardCharsets.UTF_8);
            if (!askpass.toFile().setExecutable(true, true)) {
                return "Error: could not make the askpass helper executable; nothing was pushed";
            }

            Map<String, String> environment = new LinkedHashMap<>(gitEnvironment());
            environment.put("GIT_ASKPASS", askpass.toString());
            environment.put("GIT_TERMINAL_PROMPT", "0");
            environment.put("GIT_PUSH_SECRET", token);

            ExecutionResult pushed = runner.run(
                    safeDirectory(List.of("git", "-C", repo.toString(), "push", "--set-upstream", remote, branch)),
                    environment,
                    GIT_TIMEOUT);
            String output = cap(pushed.output()).replace(token, "***");
            if (pushed.timedOut()) {
                return "Error: git push timed out after " + GIT_TIMEOUT.toSeconds() + "s" + tail(output);
            }
            if (pushed.exitCode() != 0) {
                return "Error: git push failed (exit " + pushed.exitCode() + ")" + tail(output);
            }
            return "Pushed " + branch + " to " + remote + " from the workspace repository." + tail(output);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Error: git push interrupted";
        } catch (IOException e) {
            return "Error: could not run git on the harness host: " + e.getMessage();
        } finally {
            if (askpass != null) {
                try {
                    Files.deleteIfExists(askpass);
                } catch (IOException ignored) {
                    // a leftover helper holds no secret: the token came from the environment
                }
            }
        }
    }

    /**
     * Where git would really connect, when a {@code url.<base>.insteadOf} or {@code pushInsteadOf} rule
     * in this repository's own config would rewrite the URL we just checked. git applies those rules
     * from every config it reads, including the workspace's, and a run can write that config with
     * run_command (and a cloned repository can tell it to), so the checked URL is not necessarily the
     * one the token reaches. Returns the rewritten URL, or null when the push goes where it says.
     */
    static String rewrittenDestination(GitRunner runner, Path repo, String remoteUrl) {
        ExecutionResult configured;
        try {
            configured = run(runner, List.of("git", "-C", repo.toString(), "config", "--get-regexp",
                    "^url\\..*\\.(insteadof|pushinsteadof)$"));
        } catch (RuntimeException e) {
            return null;
        }
        if (configured == null || configured.exitCode() != 0 || configured.output() == null) {
            return null;
        }
        String bestPrefix = null;
        String bestBase = null;
        for (String line : configured.output().split("\n")) {
            String trimmed = line.trim();
            int space = trimmed.indexOf(' ');
            if (space <= 0) {
                continue;
            }
            String key = trimmed.substring(0, space);
            String value = trimmed.substring(space + 1).trim();
            // key is url.<base>.insteadof, so the base is what sits between the first and last dots
            int firstDot = key.indexOf('.');
            int lastDot = key.lastIndexOf('.');
            if (firstDot < 0 || lastDot <= firstDot || value.isEmpty()) {
                continue;
            }
            String base = key.substring(firstDot + 1, lastDot);
            if (remoteUrl.startsWith(value) && (bestPrefix == null || value.length() > bestPrefix.length())) {
                bestPrefix = value;
                bestBase = base;
            }
        }
        if (bestPrefix == null) {
            return null;
        }
        String rewritten = bestBase + remoteUrl.substring(bestPrefix.length());
        return rewritten.equals(remoteUrl) ? null : rewritten;
    }

    /**
     * The URL a push would actually go to. A remote name is resolved through git, so a remote added with
     * {@code git remote add evil https://...} is checked by the URL it points at rather than by its name;
     * an argument that is already a URL is taken as one.
     */
    static String resolveRemoteUrl(GitRunner runner, Path repo, String remote) {
        if (looksLikeUrl(remote)) {
            return remote;
        }
        ExecutionResult resolved = run(runner, List.of("git", "-C", repo.toString(), "remote", "get-url", remote));
        if (resolved == null) {
            throw new IllegalStateException("could not run git to resolve the remote '" + remote + "'");
        }
        if (resolved.exitCode() != 0 || resolved.output() == null || resolved.output().isBlank()) {
            throw new IllegalStateException("no remote named '" + remote + "' in the workspace repository");
        }
        return resolved.output().trim();
    }

    private static boolean looksLikeUrl(String remote) {
        return remote.contains("://") || remote.startsWith("git@") || remote.startsWith("/") || remote.startsWith("./");
    }

    /**
     * Whether a push to this URL is allowed. An entry is one of:
     * {@code host} (any repository on that host), {@code host/owner} (any repository of that owner),
     * {@code host/owner/repo} (that repository), {@code *.host} for subdomains, or a literal prefix for
     * a remote that is not on the network at all, such as the file URL a test pushes to.
     */
    static boolean remoteAllowed(List<String> allowed, String remoteUrl) {
        if (allowed == null || allowed.isEmpty() || remoteUrl == null || remoteUrl.isBlank()) {
            return false;
        }
        String url = stripGitSuffix(remoteUrl.trim());
        String hostAndPath = hostAndPath(url);
        for (String raw : allowed) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String entry = stripGitSuffix(raw.trim());
            if (entry.startsWith("file:") || entry.startsWith("/")) {
                if (url.startsWith(entry)) {
                    return true;
                }
                continue;
            }
            if (hostAndPath == null) {
                continue;
            }
            String host = hostOf(hostAndPath);
            String path = pathOf(hostAndPath);
            if (!hostMatches(entry.contains("/") ? hostOf(entry) : entry, host)) {
                continue;
            }
            String entryPath = pathOf(entry);
            if (entryPath.isEmpty()
                    || path.equals(entryPath)
                    || (entryPath.endsWith("/*") && path.startsWith(entryPath.substring(0, entryPath.length() - 1)))) {
                return true;
            }
        }
        return false;
    }

    private static String describeAllowed(List<String> allowed) {
        return allowed == null || allowed.isEmpty()
                ? "nothing, because GIT_PUSH_ALLOWED_REMOTES is not set"
                : String.join(", ", allowed);
    }

    private static String stripGitSuffix(String url) {
        String trimmed = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        return trimmed.endsWith(".git") ? trimmed.substring(0, trimmed.length() - 4) : trimmed;
    }

    /** {@code host/owner/repo} for a URL this harness can reason about, or null when it has no host. */
    private static String hostAndPath(String url) {
        String rest;
        int scheme = url.indexOf("://");
        if (scheme >= 0) {
            rest = url.substring(scheme + 3);
            int at = rest.indexOf('@');
            if (at >= 0) {
                rest = rest.substring(at + 1);
            }
        } else {
            int at = url.indexOf('@');
            int colon = url.indexOf(':');
            if (at < 0 || colon < at) {
                return null;
            }
            rest = url.substring(at + 1, colon) + "/" + url.substring(colon + 1);
        }
        return rest;
    }

    private static String hostOf(String hostAndPath) {
        int slash = hostAndPath.indexOf('/');
        return (slash < 0 ? hostAndPath : hostAndPath.substring(0, slash)).toLowerCase(java.util.Locale.ROOT);
    }

    private static String pathOf(String hostAndPath) {
        int slash = hostAndPath.indexOf('/');
        return slash < 0 ? "" : hostAndPath.substring(slash + 1);
    }

    private static boolean hostMatches(String entryHost, String host) {
        String rule = entryHost.toLowerCase(java.util.Locale.ROOT);
        if (rule.startsWith("*.")) {
            String suffix = rule.substring(1);
            return host.length() > suffix.length() && host.endsWith(suffix);
        }
        return rule.equals(host);
    }

    private static Tool commitTool(WorkspaceManager workspaces, GitRunner runner) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("message")
                .put("type", "string")
                .put("description", "The commit message. Its first line becomes the subject.");
        ObjectNode paths = props.putObject("paths");
        paths.put("type", "array");
        paths.put("description", "Optional paths, relative to the repository, to stage before committing. "
                + "Without it the commit takes whatever is already staged.");
        paths.putObject("items").put("type", "string");
        props.putObject("path")
                .put("type", "string")
                .put("description", "A directory inside the workspace that sits in the repository to commit to. "
                        + "Defaults to the workspace root.");
        schema.putArray("required").add("message");
        schema.put("additionalProperties", false);

        return new Tool(
                COMMIT_TOOL,
                "Stages the paths you name, then commits what is staged in the workspace's git repository. The "
                        + "commit is authored and committed as " + AUTHOR_NAME + " <" + AUTHOR_EMAIL + ">, never an "
                        + "agent name, and the message is the one passed in this call. Refuses when nothing is "
                        + "staged. It never pushes: a commit stays in the workspace repository, and git_push is "
                        + "the tool that sends a branch to a remote.",
                schema,
                (ctx, args) -> handleCommit(workspaces, runner, ctx, args)
        );
    }

    static String handleCommit(WorkspaceManager workspaces, GitRunner runner, Tool.Context ctx, JsonNode args) {
        String message = args.path("message").asText("");
        if (message.isBlank()) {
            return "Error: 'message' must not be blank";
        }

        Path repo;
        try {
            repo = repositoryRoot(workspaces, runner, ctx, args);
        } catch (RuntimeException e) {
            return "Error: " + e.getMessage();
        }

        List<String> paths = new ArrayList<>();
        JsonNode rawPaths = args.get("paths");
        if (rawPaths != null && rawPaths.isArray()) {
            for (JsonNode node : rawPaths) {
                String raw = node.asText("").trim();
                if (raw.isEmpty()) {
                    continue;
                }
                String problem = checkRepoRelative(raw);
                if (problem != null) {
                    return problem;
                }
                paths.add(raw);
            }
        }

        if (!paths.isEmpty()) {
            List<String> add = new ArrayList<>(List.of("git", "-C", repo.toString(), "add", "--"));
            add.addAll(paths);
            ExecutionResult added = run(runner, add);
            String problem = problemWith("git add", added);
            if (problem != null) {
                return problem;
            }
        }

        ExecutionResult staged = run(runner, List.of("git", "-C", repo.toString(), "diff", "--cached", "--name-only"));
        String stagedProblem = problemWith("git diff --cached", staged);
        if (stagedProblem != null) {
            return stagedProblem;
        }
        List<String> stagedFiles = staged.output().lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty())
                .toList();
        if (stagedFiles.isEmpty()) {
            return "Error: nothing is staged in " + repo + ", so there is nothing to commit. Stage the files "
                    + "first (git add through run_command) or pass paths to this call.";
        }

        Path messageFile = null;
        try {
            messageFile = Files.createTempFile("theharness-commit-", ".txt");
            Files.writeString(messageFile, message, StandardCharsets.UTF_8);
            List<String> commit = List.of(
                    "git", "-C", repo.toString(),
                    "-c", "user.name=" + AUTHOR_NAME,
                    "-c", "user.email=" + AUTHOR_EMAIL,
                    "-c", "commit.gpgsign=false",
                    "commit", "--no-verify", "--cleanup=strip", "-F", messageFile.toString());
            ExecutionResult committed = run(runner, commit);
            String commitProblem = problemWith("git commit", committed);
            if (commitProblem != null) {
                return commitProblem;
            }
        } catch (IOException e) {
            return "Error: could not hand the commit message to git: " + e.getMessage();
        } finally {
            if (messageFile != null) {
                try {
                    Files.deleteIfExists(messageFile);
                } catch (IOException ignored) {
                    // A leftover file in the host's temp directory is not worth failing the commit over.
                }
            }
        }

        String sha = outputOf(run(runner, List.of("git", "-C", repo.toString(), "rev-parse", "--short", "HEAD")), "unknown");
        String branch = outputOf(run(runner, List.of("git", "-C", repo.toString(), "rev-parse", "--abbrev-ref", "HEAD")), "HEAD");
        String subject = message.lines().findFirst().orElse(message).trim();
        return "Committed " + sha + " on " + branch + " (" + stagedFiles.size() + " file"
                + (stagedFiles.size() == 1 ? "" : "s") + "): " + subject + ". Nothing was pushed.";
    }

    private static Tool diffTool(WorkspaceManager workspaces, GitRunner runner) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("path")
                .put("type", "string")
                .put("description", "A directory inside the workspace to report on. Defaults to the workspace root.");
        schema.putArray("required");
        schema.put("additionalProperties", false);

        return new Tool(
                DIFF_TOOL,
                "Returns the unified diff of everything in the workspace's git repository that differs from HEAD, "
                        + "including files git does not track yet, so a run can show what it actually did. Read it "
                        + "before git_commit: a commit moves HEAD and the diff goes empty. Cut at "
                        + MAX_DIFF_CHARS + " characters with a marker when it is longer.",
                schema,
                (ctx, args) -> handleDiff(workspaces, runner, ctx, args)
        );
    }

    static String handleDiff(WorkspaceManager workspaces, GitRunner runner, Tool.Context ctx, JsonNode args) {
        Path repo;
        Path start;
        try {
            repo = repositoryRoot(workspaces, runner, ctx, args);
            String rawPath = args.path("path").asText(".").trim();
            start = WorkspaceScanTools.resolveTarget(workspaces, ctx, rawPath.isEmpty() ? "." : rawPath);
        } catch (RuntimeException e) {
            return "Error: " + e.getMessage();
        }
        String scope = start.equals(repo)
                ? null
                : repo.relativize(start).toString().replace('\\', '/');

        ExecutionResult head = run(runner, List.of("git", "-C", repo.toString(), "rev-parse", "--verify", "--quiet", "HEAD"));
        boolean hasCommit = head != null && !head.timedOut() && head.exitCode() == 0;

        StringBuilder diff = new StringBuilder();
        if (hasCommit) {
            List<String> command = new ArrayList<>(List.of(
                    "git", "-C", repo.toString(), "-c", "core.quotepath=false",
                    "diff", "--no-color", "--no-ext-diff", "--no-textconv", "HEAD"));
            if (scope != null) {
                command.add("--");
                command.add(scope);
            }
            ExecutionResult tracked = run(runner, command);
            String problem = problemWith("git diff", tracked);
            if (problem != null) {
                return problem;
            }
            if (!tracked.output().isBlank()) {
                diff.append(tracked.output().stripTrailing()).append('\n');
            }
        }

        // Files git does not track yet. In a repository with no commit at all, the index is the only
        // baseline there is, so the staged files are new files too.
        List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString(), "ls-files", "-z"));
        if (hasCommit) {
            command.add("--others");
        } else {
            command.add("--cached");
            command.add("--others");
        }
        command.add("--exclude-standard");
        if (scope != null) {
            command.add("--");
            command.add(scope);
        }
        ExecutionResult listed = run(runner, command);
        String listProblem = problemWith("git ls-files", listed);
        if (listProblem != null) {
            return listProblem;
        }

        List<String> skipped = new ArrayList<>();
        for (String relative : listed.output().split("\0")) {
            String path = relative.trim();
            if (path.isEmpty()) {
                continue;
            }
            Path file = repo.resolve(path);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            try {
                if (Files.size(file) > MAX_UNTRACKED_FILE_BYTES) {
                    skipped.add(path);
                    continue;
                }
                diff.append(newFileDiff(path, file));
            } catch (IOException e) {
                skipped.add(path);
            }
        }

        if (diff.length() == 0) {
            return "No changes: " + (scope == null ? "the workspace repository" : scope)
                    + " matches HEAD (nothing modified, staged or untracked).";
        }
        String text = diff.toString();
        if (text.length() > MAX_DIFF_CHARS) {
            return text.substring(0, MAX_DIFF_CHARS) + "\n...[truncated at " + MAX_DIFF_CHARS
                    + " characters; pass path to get_diff to report on one directory]";
        }
        if (!skipped.isEmpty()) {
            return text + "...[skipped " + skipped.size() + " file(s) over " + MAX_UNTRACKED_FILE_BYTES
                    + " bytes: " + String.join(", ", skipped) + "]";
        }
        return text.stripTrailing();
    }

    /**
     * One untracked file as a unified diff against nothing, in the shape git writes it, so a reader can
     * paste the whole result into {@code git apply} if it wants to.
     */
    static String newFileDiff(String relative, Path file) throws IOException {
        StringBuilder out = new StringBuilder();
        out.append("diff --git a/").append(relative).append(" b/").append(relative).append('\n');
        out.append("new file mode 100644\n");
        if (WorkspaceFileTools.looksBinary(file)) {
            out.append("Binary files /dev/null and b/").append(relative).append(" differ\n");
            return out.toString();
        }
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (CharacterCodingException notText) {
            out.append("Binary files /dev/null and b/").append(relative).append(" differ\n");
            return out.toString();
        }
        List<String> lines = text.lines().toList();
        out.append("--- /dev/null\n");
        out.append("+++ b/").append(relative).append('\n');
        if (!lines.isEmpty()) {
            out.append("@@ -0,0 +1,").append(lines.size()).append(" @@\n");
            for (String line : lines) {
                out.append('+').append(line).append('\n');
            }
            if (!text.endsWith("\n")) {
                out.append("\\ No newline at end of file\n");
            }
        }
        return out.toString();
    }

    /**
     * The repository the call works on: the git top level of {@code path}, which has to be the
     * workspace itself or a directory inside it. A top level anywhere else is refused, so a tool can
     * never touch a repository that happens to sit above the workspace on the host.
     */
    static Path repositoryRoot(WorkspaceManager workspaces, GitRunner runner, Tool.Context ctx, JsonNode args) {
        String rawPath = args.path("path").asText(".").trim();
        if (rawPath.isEmpty()) {
            rawPath = ".";
        }
        Path workspace = ctx != null ? ctx.workspace() : null;
        if (workspace == null) {
            throw new IllegalStateException("this run has no workspace to work in");
        }
        Path dir = WorkspaceScanTools.resolveTarget(workspaces, ctx, rawPath);
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("not a directory: " + rawPath);
        }

        ExecutionResult top = run(runner, List.of("git", "-C", dir.toString(), "rev-parse", "--show-toplevel"));
        if (top == null) {
            throw new IllegalStateException("could not run git on the harness host");
        }
        if (top.timedOut()) {
            throw new IllegalStateException("git rev-parse timed out after " + GIT_TIMEOUT.toSeconds() + "s");
        }
        if (top.exitCode() != 0) {
            throw new IllegalArgumentException("no git repository at " + rawPath + " ("
                    + firstLine(top.output()) + ")");
        }
        Path root = Path.of(top.output().trim()).toAbsolutePath().normalize();
        Path workspaceRoot = workspace.toAbsolutePath().normalize();
        if (!root.startsWith(workspaceRoot)) {
            throw new IllegalArgumentException("the repository at " + root + " is outside the workspace, so it is refused");
        }
        return root;
    }

    /** A path given to git has to stay inside the repository: relative, and with no {@code ..} in it. */
    static String checkRepoRelative(String raw) {
        if (raw.startsWith("/") || raw.startsWith("\\")) {
            return "Error: paths must be relative to the repository, not absolute: " + raw;
        }
        Path normalized;
        try {
            normalized = Path.of(raw).normalize();
        } catch (InvalidPathException e) {
            return "Error: not a usable path: " + raw;
        }
        if (normalized.startsWith("..")) {
            return "Error: a path that leaves the repository is refused: " + raw;
        }
        return null;
    }

    private static String problemWith(String what, ExecutionResult result) {
        if (result == null) {
            return "Error: could not run git on the harness host";
        }
        if (result.timedOut()) {
            return "Error: " + what + " timed out after " + GIT_TIMEOUT.toSeconds() + "s" + tail(cap(result.output()));
        }
        if (result.exitCode() != 0) {
            return "Error: " + what + " failed (exit " + result.exitCode() + ")" + tail(cap(result.output()));
        }
        return null;
    }

    private static String outputOf(ExecutionResult result, String fallback) {
        if (result == null || result.exitCode() != 0 || result.output() == null) {
            return fallback;
        }
        String text = result.output().trim();
        return text.isEmpty() ? fallback : text;
    }

    private static ExecutionResult run(GitRunner runner, List<String> command) {
        try {
            return runner.run(safeDirectory(command), gitEnvironment(), GIT_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException e) {
            return new ExecutionResult(-1, "could not run git: " + e.getMessage(), false);
        }
    }

    /**
     * git refuses a repository owned by another user ("dubious ownership"). The workspace is handed to
     * the sandbox uid so the container's git can work in it, and the harness still has to read and
     * commit in the same tree, so every git command here says which tree it is allowed to touch.
     */
    static List<String> safeDirectory(List<String> command) {
        if (command.isEmpty() || !"git".equals(command.get(0))) {
            return command;
        }
        List<String> out = new ArrayList<>(command.size() + 2);
        out.add("git");
        out.add("-c");
        out.add("safe.directory=*");
        out.addAll(command.subList(1, command.size()));
        return out;
    }

    /**
     * The environment every git command gets: the host's own git configuration is kept out of it, so
     * no signing key, credential helper, {@code insteadOf} rewrite or terminal prompt can reach a
     * command the model asked for, and the author and committer are fixed to the person the workspace
     * belongs to.
     */
    static Map<String, String> gitEnvironment() {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("GIT_CONFIG_GLOBAL", "/dev/null");
        environment.put("GIT_CONFIG_SYSTEM", "/dev/null");
        environment.put("GIT_TERMINAL_PROMPT", "0");
        environment.put("GIT_ASKPASS", "/bin/false");
        environment.put("GIT_AUTHOR_NAME", AUTHOR_NAME);
        environment.put("GIT_AUTHOR_EMAIL", AUTHOR_EMAIL);
        environment.put("GIT_COMMITTER_NAME", AUTHOR_NAME);
        environment.put("GIT_COMMITTER_EMAIL", AUTHOR_EMAIL);
        return environment;
    }

    private static String firstLine(String output) {
        if (output == null || output.isBlank()) {
            return "git said nothing";
        }
        return output.lines().findFirst().orElse("git said nothing").trim();
    }

    private static String cap(String output) {
        if (output == null) {
            return "";
        }
        String text = output.strip();
        if (text.length() <= MAX_GIT_OUTPUT_CHARS) {
            return text;
        }
        return text.substring(0, MAX_GIT_OUTPUT_CHARS) + "\n...[truncated at " + MAX_GIT_OUTPUT_CHARS + " characters]";
    }

    private static String tail(String output) {
        return output == null || output.isEmpty() ? "" : "\n" + output;
    }

    /**
     * Runs git on the host with the given environment, capturing output to a temp file so a chatty
     * command cannot fill memory.
     */
    private static ExecutionResult runGit(List<String> command, Map<String, String> environment, Duration timeout)
            throws IOException, InterruptedException {
        Path log = Files.createTempFile("theharness-git-", ".log");
        try {
            ProcessBuilder builder = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile());
            builder.environment().putAll(environment);
            Process process = builder.start();
            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            String output = Files.exists(log) ? Files.readString(log, StandardCharsets.UTF_8) : "";
            if (!finished) {
                return new ExecutionResult(-1, output, true);
            }
            return new ExecutionResult(process.exitValue(), output, false);
        } finally {
            Files.deleteIfExists(log);
        }
    }
}

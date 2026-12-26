package com.agent.app.tools;

import com.agent.app.config.Config;
import com.agent.app.metrics.HarnessMetrics;
import com.agent.app.tools.SandboxExecutor.ExecutionResult;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

public final class HostFetchTools {

    public static final String FETCH_TOOL = "fetch_url";
    public static final String CLONE_TOOL = "git_clone";

    /** Hosts a run may read from when {@code FETCH_ALLOWED_HOSTS} says nothing. */
    public static final List<String> DEFAULT_HOSTS = List.of(
            "github.com",
            "api.github.com",
            "codeload.github.com",
            "raw.githubusercontent.com",
            "gist.githubusercontent.com",
            "objects.githubusercontent.com"
    );

    static final int MAX_BODY_BYTES = 200_000;
    static final int MAX_CLONE_OUTPUT_BYTES = 16_384;
    static final int MAX_REDIRECTS = 5;
    static final Duration FETCH_TIMEOUT = Duration.ofSeconds(30);
    static final Duration CLONE_TIMEOUT = Duration.ofSeconds(120);

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private HostFetchTools() {}

    /** One response, with the body left unread so the caller can stop at a byte limit. */
    record FetchResponse(int status, String location, String contentType, InputStream body) {}

    @FunctionalInterface
    interface Fetcher {
        FetchResponse fetch(URI uri, Duration timeout) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    interface CommandRunner {
        ExecutionResult run(List<String> command, Duration timeout) throws IOException, InterruptedException;
    }

    record Body(String text, boolean truncated) {}

    public static List<Tool> createAll(WorkspaceManager workspaces) {
        RepoCache cache = Config.isCloneCacheEnabled()
                ? new RepoCache(
                        Config.getCloneCacheDir(),
                        Duration.ofSeconds(Config.getCloneCacheTtlSeconds()),
                        Clock.systemUTC(),
                        HostFetchTools::runGit,
                        Config.getCloneCacheMaxBytes())
                : null;
        if (cache != null) {
            HarnessMetrics.bindRepoCache(cache::stats, cache::evictionCount, cache::weightBytes, cache::entryCount);
        }
        return createAll(Config.getFetchAllowedHosts(), HostFetchTools::fetchOverHttp, HostFetchTools::runGit, workspaces, cache);
    }

    static List<Tool> createAll(
            List<String> allowedHosts,
            Fetcher fetcher,
            CommandRunner runner,
            WorkspaceManager workspaces
    ) {
        return createAll(allowedHosts, fetcher, runner, workspaces, null);
    }

    static List<Tool> createAll(
            List<String> allowedHosts,
            Fetcher fetcher,
            CommandRunner runner,
            WorkspaceManager workspaces,
            RepoCache cache
    ) {
        Objects.requireNonNull(workspaces, "workspaces must not be null");
        List<String> allowed = allowedHosts == null || allowedHosts.isEmpty() ? DEFAULT_HOSTS : List.copyOf(allowedHosts);
        return List.of(
                fetchTool(allowed, fetcher),
                cloneTool(allowed, runner, workspaces, cache)
        );
    }

    private static Tool fetchTool(List<String> allowed, Fetcher fetcher) {
        return new Tool(
                FETCH_TOOL,
                "Fetches one public page over HTTPS on the harness host, without the sandbox needing a network, "
                        + "and returns it as text (cut at " + MAX_BODY_BYTES + " bytes). GET only, no credentials, "
                        + "no request body. Allowed hosts: " + String.join(", ", allowed) + ". Anything else, "
                        + "including a redirect to anything else, is refused.",
                fetchSchema(),
                (ctx, args) -> handleFetch(allowed, fetcher, args)
        );
    }

    private static Tool cloneTool(List<String> allowed, CommandRunner runner, WorkspaceManager workspaces, RepoCache cache) {
        return new Tool(
                CLONE_TOOL,
                "Clones one public repository over HTTPS on the harness host into the run workspace, so it shows up "
                        + "at /workspace/<path> in the sandbox. Shallow: depth 1, single branch, no tags, no "
                        + "submodules. A repository this host has cloned recently comes from its local mirror "
                        + "instead of the network. Allowed hosts: " + String.join(", ", allowed) + ".",
                cloneSchema(),
                (ctx, args) -> handleClone(allowed, runner, workspaces, cache, ctx, args)
        );
    }

    private static ObjectNode fetchSchema() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("url")
                .put("type", "string")
                .put("description", "Absolute https URL on an allowed host.");
        schema.putArray("required").add("url");
        schema.put("additionalProperties", false);
        return schema;
    }

    private static ObjectNode cloneSchema() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("url")
                .put("type", "string")
                .put("description", "Absolute https URL of the repository, for example https://github.com/owner/name.");
        props.putObject("path")
                .put("type", "string")
                .put("description", "Directory inside /workspace to clone into. Defaults to the repository name.");
        schema.putArray("required").add("url");
        schema.put("additionalProperties", false);
        return schema;
    }

    static String handleFetch(List<String> allowed, Fetcher fetcher, JsonNode args) {
        String rawUrl = args.path("url").asText("").trim();
        String problem = checkUrl(allowed, rawUrl);
        if (problem != null) {
            return problem;
        }

        URI uri = URI.create(rawUrl);
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            FetchResponse response;
            try {
                response = fetcher.fetch(uri, FETCH_TIMEOUT);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "Error: fetch interrupted for " + uri;
            } catch (IOException e) {
                return "Error: could not fetch " + uri + ": " + e.getMessage();
            }

            if (isRedirect(response.status())) {
                String location = response.location();
                // The redirect body is never read, so it is released here: a stream left open holds
                // its pooled connection, and a run that follows a chain of redirects would leak one
                // connection per hop until the client pool is empty.
                closeQuietly(response.body());
                if (location == null || location.isBlank()) {
                    return "Error: " + uri + " answered HTTP " + response.status() + " without a location";
                }
                URI next;
                try {
                    next = uri.resolve(location.trim());
                } catch (IllegalArgumentException e) {
                    return "Error: " + uri + " redirected to something that is not a URL: " + location;
                }
                String redirectProblem = checkUrl(allowed, next.toString());
                if (redirectProblem != null) {
                    return "Error: " + uri + " redirected to " + next + ", which is refused. " + redirectProblem;
                }
                uri = next;
                continue;
            }

            if (response.status() < 200 || response.status() >= 300) {
                closeQuietly(response.body());
                return "Error: " + uri + " answered HTTP " + response.status();
            }

            Body body;
            try {
                body = readCapped(response.body());
            } catch (IOException e) {
                return "Error: could not read the body of " + uri + ": " + e.getMessage();
            }
            if (body.text().isBlank()) {
                return "Error: " + uri + " answered HTTP " + response.status() + " with an empty body";
            }
            String text = body.truncated()
                    ? body.text() + "\n...[truncated at " + MAX_BODY_BYTES + " bytes]"
                    : body.text();
            return "status: " + response.status()
                    + "\nurl: " + uri
                    + "\ncontent_type: " + response.contentType()
                    + "\n\n" + text;
        }
        return "Error: " + rawUrl + " redirected more than " + MAX_REDIRECTS + " times";
    }

    /**
     * A clone made on the host belongs to whoever the harness runs as. The sandbox runs as its own uid,
     * and git refuses a repository it does not own with "dubious ownership", so the clone is handed over
     * before the run touches it. A host that cannot do it says so instead of pretending.
     */
    private static String handToSandboxUid(CommandRunner runner, Path target) {
        int uid = Config.getSandboxUid();
        try {
            ExecutionResult result = runner.run(
                    List.of("chown", "-R", uid + ":" + uid, target.toString()), Duration.ofSeconds(60));
            if (result.exitCode() == 0) {
                return "";
            }
            return " The host could not hand it to uid " + uid + " (chown exited "
                    + result.exitCode() + "), so git inside the sandbox may refuse it as another user's.";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } catch (IOException e) {
            return " The host could not hand it to uid " + uid + " (" + e.getMessage()
                    + "), so git inside the sandbox may refuse it as another user's.";
        }
    }

    static String handleClone(
            List<String> allowed,
            CommandRunner runner,
            WorkspaceManager workspaces,
            RepoCache cache,
            Tool.Context ctx,
            JsonNode args
    ) {
        String rawUrl = args.path("url").asText("").trim();
        String problem = checkUrl(allowed, rawUrl);
        if (problem != null) {
            return problem;
        }
        Path workspace = ctx != null ? ctx.workspace() : null;
        if (workspace == null) {
            return "Error: this run has no workspace to clone into";
        }

        String directory = args.path("path").asText("").trim();
        if (directory.isEmpty()) {
            directory = directoryNameFor(rawUrl);
        }
        Path target;
        try {
            target = workspaces.resolveInDirectory(workspace, directory);
        } catch (RuntimeException e) {
            return "Error: " + e.getMessage();
        }

        try {
            if (Files.isDirectory(target) && !isEmpty(target)) {
                return "Error: " + directory + " already exists in the workspace and is not empty";
            }
            Files.createDirectories(target);
        } catch (IOException e) {
            return "Error: could not prepare " + directory + " in the workspace: " + e.getMessage();
        }

        String source = rawUrl;
        String from = "github.com";
        if (cache != null) {
            try {
                Path mirror = cache.ensure(rawUrl);
                source = "file://" + mirror;
                long ageMs = cache.ageMs(mirror);
                from = "the local mirror" + (ageMs >= 0 ? " (" + (ageMs / 1000) + "s old)" : "");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "Error: git clone interrupted";
            } catch (IOException | RuntimeException e) {
                // A cache that cannot be made or refreshed must not cost the clone.
                source = rawUrl;
                from = "github.com, after the local mirror failed: " + e.getMessage();
            }
        }

        List<String> command = List.of(
                "git", "-c", "credential.helper=", "-c", "protocol.version=2",
                "clone", "--depth", "1", "--single-branch", "--no-tags", "--no-recurse-submodules",
                "--", source, target.toString()
        );
        ExecutionResult result;
        try {
            result = runner.run(command, CLONE_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Error: git clone interrupted";
        } catch (IOException e) {
            return "Error: could not run git on the harness host: " + e.getMessage();
        }

        String output = cap(result.output(), MAX_CLONE_OUTPUT_BYTES);
        if (result.timedOut()) {
            return "Error: git clone timed out after " + CLONE_TIMEOUT.toSeconds() + "s" + tail(output);
        }
        if (result.exitCode() != 0) {
            return "Error: git clone failed (exit " + result.exitCode() + ")" + tail(output);
        }
        if (cache != null && !source.equals(rawUrl)) {
            // The clone's origin is the mirror; point it back at the real repository so a later fetch
            // or push in the workspace goes where the run asked for.
            try {
                runner.run(List.of("git", "-C", target.toString(), "remote", "set-url", "origin", rawUrl),
                        Duration.ofSeconds(30));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // the clone itself is done; origin only matters for the run's own git commands
            }
        }
        String owned = handToSandboxUid(runner, target);
        return "Cloned " + rawUrl + " into " + directory
                + ", which is /workspace/" + directory + " inside the sandbox, from " + from + "." + owned
                + tail(output);
    }

    /**
     * Rejects everything that is not a plain https URL on an allowed host: no credentials in the URL,
     * no other port, no other scheme.
     */
    static String checkUrl(List<String> allowed, String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "Error: 'url' must not be blank";
        }
        URI uri;
        try {
            uri = new URI(rawUrl.trim());
        } catch (URISyntaxException e) {
            return "Error: not a valid URL: " + rawUrl;
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            return "Error: only https URLs are fetched, got: " + rawUrl;
        }
        if (uri.getUserInfo() != null) {
            return "Error: a URL with credentials in it is refused: " + rawUrl;
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            return "Error: the URL has no host: " + rawUrl;
        }
        if (uri.getPort() != -1 && uri.getPort() != 443) {
            return "Error: only the default https port is fetched, got: " + uri.getPort();
        }
        if (!hostAllowed(allowed, uri.getHost())) {
            return "Error: " + uri.getHost() + " is not on the allowlist. Allowed hosts: "
                    + String.join(", ", allowed);
        }
        return null;
    }

    /** Exact host, or a {@code *.example.com} entry matching one or more leading labels. */
    static boolean hostAllowed(List<String> allowed, String host) {
        if (host == null) {
            return false;
        }
        String candidate = host.toLowerCase(Locale.ROOT);
        if (candidate.endsWith(".")) {
            candidate = candidate.substring(0, candidate.length() - 1);
        }
        for (String entry : allowed) {
            if (entry == null) {
                continue;
            }
            String rule = entry.trim().toLowerCase(Locale.ROOT);
            if (rule.startsWith("*.")) {
                String suffix = rule.substring(1);
                if (candidate.length() > suffix.length() && candidate.endsWith(suffix)) {
                    return true;
                }
            } else if (!rule.isEmpty() && rule.equals(candidate)) {
                return true;
            }
        }
        return false;
    }

    public static List<String> parseHosts(String raw) {
        List<String> hosts = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return hosts;
        }
        for (String piece : raw.split(",")) {
            String host = piece.trim().toLowerCase(Locale.ROOT);
            if (!host.isEmpty()) {
                hosts.add(host);
            }
        }
        return hosts;
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
            // The caller has already decided what to answer; a close failure cannot change it.
        }
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    static Body readCapped(InputStream stream) throws IOException {
        if (stream == null) {
            return new Body("", false);
        }
        try (stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = stream.read(chunk)) != -1) {
                int room = MAX_BODY_BYTES - out.size();
                if (room <= 0) {
                    return new Body(out.toString(StandardCharsets.UTF_8), true);
                }
                out.write(chunk, 0, Math.min(read, room));
                if (read > room) {
                    return new Body(out.toString(StandardCharsets.UTF_8), true);
                }
            }
            return new Body(out.toString(StandardCharsets.UTF_8), false);
        }
    }

    private static String directoryNameFor(String rawUrl) {
        String path = URI.create(rawUrl).getPath();
        String name = path == null ? "" : path;
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        if (name.endsWith(".git")) {
            name = name.substring(0, name.length() - 4);
        }
        name = name.replaceAll("[^A-Za-z0-9._-]", "");
        if (name.isBlank() || ".".equals(name) || "..".equals(name)) {
            return "repo";
        }
        return name;
    }

    private static boolean isEmpty(Path directory) throws IOException {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.findAny().isEmpty();
        }
    }

    private static String cap(String output, int limit) {
        if (output == null) {
            return "";
        }
        if (output.length() <= limit) {
            return output;
        }
        return output.substring(0, limit) + "\n...[truncated at " + limit + " chars]";
    }

    private static String tail(String output) {
        return output == null || output.isEmpty() ? "" : "\n" + output;
    }

    private static FetchResponse fetchOverHttp(URI uri, Duration timeout) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("User-Agent", "theharness")
                .header("Accept", "text/plain, text/html;q=0.9, application/json;q=0.9, */*;q=0.5")
                .GET()
                .build();
        HttpResponse<InputStream> response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        return new FetchResponse(
                response.statusCode(),
                response.headers().firstValue("Location").orElse(null),
                response.headers().firstValue("Content-Type").orElse(""),
                response.body()
        );
    }

    /**
     * Runs git on the host with the user's own git configuration kept out of it: no credential helper,
     * no {@code insteadOf} rewrite, and no terminal prompt, so a private or rewritten URL fails instead
     * of reaching for a key that belongs to the person running the harness.
     */
    private static ExecutionResult runGit(List<String> command, Duration timeout)
            throws IOException, InterruptedException {
        Path log = Files.createTempFile("theharness-git-", ".log");
        try {
            ProcessBuilder builder = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile());
            builder.environment().put("GIT_TERMINAL_PROMPT", "0");
            builder.environment().put("GIT_ASKPASS", "/bin/false");
            builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
            builder.environment().put("GIT_CONFIG_SYSTEM", "/dev/null");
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

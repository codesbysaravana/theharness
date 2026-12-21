package com.agent.app.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.tools.SandboxExecutor.ExecutionResult;
import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HostFetchToolsTest {

    private static final List<String> ALLOWED =
            List.of("github.com", "raw.githubusercontent.com", "*.example.com");

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void fetchReturnsThePageTextForAnAllowedHost() {
        HostFetchTools.Fetcher fetcher = new FakeFetcher(
                new HostFetchTools.FetchResponse(200, null, "text/plain", stream("hello from the page")));

        String output = HostFetchTools.handleFetch(ALLOWED, fetcher, args("url", "https://github.com/owner/name"));

        assertTrue(output.startsWith("status: 200"), output);
        assertTrue(output.contains("hello from the page"), output);
        assertTrue(output.contains("url: https://github.com/owner/name"), output);
        assertFalse(output.startsWith("Error:"), output);
    }

    @Test
    void fetchRefusesAHostThatIsNotOnTheListWithoutContactingIt() {
        FakeFetcher fetcher = new FakeFetcher(
                new HostFetchTools.FetchResponse(200, null, "text/plain", stream("should never be read")));

        String output = HostFetchTools.handleFetch(ALLOWED, fetcher, args("url", "https://evil.test/steal"));

        assertTrue(output.startsWith("Error:"), output);
        assertTrue(output.contains("evil.test is not on the allowlist"), output);
        assertTrue(output.contains("github.com"), "the refusal says what is allowed");
        assertTrue(fetcher.requested.isEmpty(), "a host off the list is never contacted");
    }

    @Test
    void fetchRefusesPlainHttpCredentialsAndOtherPorts() {
        FakeFetcher fetcher = new FakeFetcher(
                new HostFetchTools.FetchResponse(200, null, "text/plain", stream("nope")));

        assertTrue(HostFetchTools.handleFetch(ALLOWED, fetcher, args("url", "http://github.com/o/n"))
                .contains("only https URLs are fetched"));
        assertTrue(HostFetchTools.handleFetch(ALLOWED, fetcher, args("url", "https://user:pw@github.com/o/n"))
                .contains("credentials in it is refused"));
        assertTrue(HostFetchTools.handleFetch(ALLOWED, fetcher, args("url", "https://github.com:8443/o/n"))
                .contains("only the default https port"));
        assertTrue(fetcher.requested.isEmpty());
    }

    @Test
    void fetchRefusesARedirectToAHostThatIsNotAllowed() {
        FakeFetcher fetcher = new FakeFetcher(
                new HostFetchTools.FetchResponse(302, "https://evil.test/steal", "", stream("")));

        String output = HostFetchTools.handleFetch(ALLOWED, fetcher, args("url", "https://github.com/o/n"));

        assertTrue(output.startsWith("Error:"), output);
        assertTrue(output.contains("redirected to https://evil.test/steal, which is refused"), output);
        assertEquals(1, fetcher.requested.size(), "the refused hop is never followed");
    }

    @Test
    void fetchFollowsARedirectToAnAllowedHost() {
        FakeFetcher fetcher = new FakeFetcher(
                new HostFetchTools.FetchResponse(302, "https://raw.githubusercontent.com/o/n/main/README.md", "", stream("")),
                new HostFetchTools.FetchResponse(200, null, "text/plain", stream("# the readme")));

        String output = HostFetchTools.handleFetch(ALLOWED, fetcher, args("url", "https://github.com/o/n/raw"));

        assertTrue(output.contains("# the readme"), output);
        assertTrue(output.contains("url: https://raw.githubusercontent.com/o/n/main/README.md"), output);
        assertEquals(2, fetcher.requested.size());
    }

    @Test
    void fetchStopsAtTheByteLimitAndSaysSo() {
        String huge = "a".repeat(HostFetchTools.MAX_BODY_BYTES + 5_000);
        HostFetchTools.Fetcher fetcher = new FakeFetcher(
                new HostFetchTools.FetchResponse(200, null, "text/plain", stream(huge)));

        String output = HostFetchTools.handleFetch(ALLOWED, fetcher, args("url", "https://github.com/o/n"));

        assertTrue(output.contains("[truncated at " + HostFetchTools.MAX_BODY_BYTES + " bytes]"), output);
        assertTrue(output.length() < huge.length(), "the whole page is not handed back");
    }

    @Test
    void fetchReportsAnHttpErrorOrAnEmptyBodyAsAFailure() {
        HostFetchTools.Fetcher missing = new FakeFetcher(
                new HostFetchTools.FetchResponse(404, null, "text/plain", stream("not found")));
        assertTrue(HostFetchTools.handleFetch(ALLOWED, missing, args("url", "https://github.com/o/n"))
                .startsWith("Error: https://github.com/o/n answered HTTP 404"));

        HostFetchTools.Fetcher empty = new FakeFetcher(
                new HostFetchTools.FetchResponse(200, null, "text/plain", stream("   ")));
        assertTrue(HostFetchTools.handleFetch(ALLOWED, empty, args("url", "https://github.com/o/n"))
                .contains("with an empty body"));
    }

    @Test
    void aWildcardEntryMatchesSubdomainsOnly() {
        assertTrue(HostFetchTools.hostAllowed(ALLOWED, "api.example.com"));
        assertTrue(HostFetchTools.hostAllowed(ALLOWED, "deep.api.example.com"));
        assertFalse(HostFetchTools.hostAllowed(ALLOWED, "example.com"), "the bare domain is not the wildcard");
        assertFalse(HostFetchTools.hostAllowed(ALLOWED, "notexample.com"));
        assertTrue(HostFetchTools.hostAllowed(List.of("GitHub.com"), "github.com"), "hosts compare case-insensitively");
    }

    @Test
    void parseHostsTrimsLowercasesAndDropsBlanks() {
        assertEquals(List.of("github.com", "*.example.com"),
                HostFetchTools.parseHosts(" GitHub.com , ,*.Example.com "));
        assertEquals(List.of(), HostFetchTools.parseHosts("  "));
        assertEquals(List.of(), HostFetchTools.parseHosts(null));
    }

    @Test
    void cloneRunsGitOnTheHostIntoTheWorkspace(@TempDir Path tempDir) throws Exception {
        List<List<String>> commands = new ArrayList<>();
        HostFetchTools.CommandRunner runner = (command, timeout) -> {
            commands.add(command);
            return new ExecutionResult(0, "Cloning into 'name'...", false);
        };
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path workspace = workspaces.ensureWorkspace("run-1");
        Tool clone = tool(HostFetchTools.createAll(ALLOWED, new FakeFetcher(), runner, workspaces),
                HostFetchTools.CLONE_TOOL);

        String output = clone.handler().apply(
                new Tool.Context("run-1", workspace),
                args("url", "https://github.com/owner/name"));

        assertTrue(output.startsWith("Cloned https://github.com/owner/name into name"), output);
        assertTrue(output.contains("/workspace/name"), "the model is told where the sandbox sees it");
        assertTrue(Files.isDirectory(workspace.resolve("name")), "the directory exists in the workspace");

        List<String> command = commands.get(0);
        assertEquals("git", command.get(0));
        assertTrue(command.contains("--depth"), "the clone is shallow");
        assertTrue(command.contains("--no-recurse-submodules"), "a clone cannot pull in submodules");
        assertEquals("https://github.com/owner/name", command.get(command.size() - 2), "the url is one argv element");
        assertEquals(workspace.resolve("name").toString(), command.get(command.size() - 1));
    }

    @Test
    void cloneHandsTheRepositoryToTheSandboxUid(@TempDir Path tempDir) throws Exception {
        List<List<String>> commands = new ArrayList<>();
        HostFetchTools.CommandRunner runner = (command, timeout) -> {
            commands.add(command);
            return new ExecutionResult(0, "", false);
        };
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path workspace = workspaces.ensureWorkspace("run-1");
        Tool clone = tool(HostFetchTools.createAll(ALLOWED, new FakeFetcher(), runner, workspaces),
                HostFetchTools.CLONE_TOOL);

        clone.handler().apply(new Tool.Context("run-1", workspace),
                args("url", "https://github.com/owner/name"));

        List<String> chown = commands.get(commands.size() - 1);
        assertEquals("chown", chown.get(0), "the clone is handed to the sandbox user, not left with the host's");
        assertEquals("-R", chown.get(1));
        int uid = com.agent.app.config.Config.getSandboxUid();
        assertEquals(uid + ":" + uid, chown.get(2));
        assertEquals(workspace.resolve("name").toString(), chown.get(3));
    }

    @Test
    void aFailedCloneIsNotHandedToAnyone(@TempDir Path tempDir) throws Exception {
        List<List<String>> commands = new ArrayList<>();
        HostFetchTools.CommandRunner runner = (command, timeout) -> {
            commands.add(command);
            return new ExecutionResult(128, "fatal: repository not found", false);
        };
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path workspace = workspaces.ensureWorkspace("run-1");
        Tool clone = tool(HostFetchTools.createAll(ALLOWED, new FakeFetcher(), runner, workspaces),
                HostFetchTools.CLONE_TOOL);

        String output = clone.handler().apply(new Tool.Context("run-1", workspace),
                args("url", "https://github.com/owner/name"));

        assertTrue(output.contains("git clone failed"), output);
        assertTrue(commands.stream().noneMatch(c -> "chown".equals(c.get(0))),
                "nothing was cloned, so there is nothing to hand over");
    }

    @Test
    void cloneUsesTheRequestedPath(@TempDir Path tempDir) throws Exception {
        HostFetchTools.CommandRunner runner = (command, timeout) -> new ExecutionResult(0, "", false);
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path workspace = workspaces.ensureWorkspace("run-1");
        Tool clone = tool(HostFetchTools.createAll(ALLOWED, new FakeFetcher(), runner, workspaces),
                HostFetchTools.CLONE_TOOL);

        String output = clone.handler().apply(
                new Tool.Context("run-1", workspace),
                args("url", "https://github.com/owner/name").put("path", "vendor/name"));

        assertTrue(output.contains("into vendor/name"), output);
        assertTrue(Files.isDirectory(workspace.resolve("vendor/name")));
    }

    @Test
    void cloneRefusesAnOffListHostAPathOutsideTheWorkspaceAndANonEmptyDirectory(@TempDir Path tempDir)
            throws Exception {
        List<List<String>> commands = new ArrayList<>();
        HostFetchTools.CommandRunner runner = (command, timeout) -> {
            commands.add(command);
            return new ExecutionResult(0, "", false);
        };
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path workspace = workspaces.ensureWorkspace("run-1");
        Tool clone = tool(HostFetchTools.createAll(ALLOWED, new FakeFetcher(), runner, workspaces),
                HostFetchTools.CLONE_TOOL);

        String offList = clone.handler().apply(
                new Tool.Context("run-1", workspace),
                args("url", "https://evil.test/owner/name"));
        assertTrue(offList.contains("is not on the allowlist"), offList);

        String escape = clone.handler().apply(
                new Tool.Context("run-1", workspace),
                args("url", "https://github.com/owner/name").put("path", "../outside"));
        assertTrue(escape.startsWith("Error:"), escape);
        assertTrue(escape.contains("escapes workspace"), escape);

        Files.createDirectories(workspace.resolve("taken"));
        Files.writeString(workspace.resolve("taken/file.txt"), "already here");
        String nonEmpty = clone.handler().apply(
                new Tool.Context("run-1", workspace),
                args("url", "https://github.com/owner/name").put("path", "taken"));
        assertTrue(nonEmpty.contains("already exists in the workspace and is not empty"), nonEmpty);

        assertTrue(commands.isEmpty(), "nothing was cloned in any of the three refusals");
    }

    @Test
    void cloneReportsANonZeroExitAsAFailure(@TempDir Path tempDir) throws Exception {
        HostFetchTools.CommandRunner runner = (command, timeout) ->
                new ExecutionResult(128, "fatal: repository not found", false);
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path workspace = workspaces.ensureWorkspace("run-1");
        Tool clone = tool(HostFetchTools.createAll(ALLOWED, new FakeFetcher(), runner, workspaces),
                HostFetchTools.CLONE_TOOL);

        String output = clone.handler().apply(
                new Tool.Context("run-1", workspace),
                args("url", "https://github.com/owner/missing"));

        assertTrue(output.startsWith("Error: git clone failed (exit 128)"), output);
        assertTrue(output.contains("repository not found"), output);
    }

    @Test
    void cloneReportsATimeoutAsAFailure(@TempDir Path tempDir) throws Exception {
        HostFetchTools.CommandRunner runner = (command, timeout) -> new ExecutionResult(-1, "", true);
        WorkspaceManager workspaces = new WorkspaceManager(tempDir.resolve("workspaces"));
        Path workspace = workspaces.ensureWorkspace("run-1");
        Tool clone = tool(HostFetchTools.createAll(ALLOWED, new FakeFetcher(), runner, workspaces),
                HostFetchTools.CLONE_TOOL);

        String output = clone.handler().apply(
                new Tool.Context("run-1", workspace),
                args("url", "https://github.com/owner/name"));

        assertTrue(output.startsWith("Error: git clone timed out"), output);
    }

    private static Tool tool(List<Tool> tools, String name) {
        return tools.stream()
                .filter(candidate -> candidate.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no tool named " + name));
    }

    private static InputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private ObjectNode args(String key, String value) {
        return mapper.createObjectNode().put(key, value);
    }

    /** Answers in the order it was given, and records every URL it was asked for. */
    @Test
    void aRedirectReleasesTheResponseBodyItDoesNotRead() {
        TrackingStream redirectBody = new TrackingStream("");
        FakeFetcher fetcher = new FakeFetcher(
                new HostFetchTools.FetchResponse(302, "https://github.com/other", "", redirectBody),
                new HostFetchTools.FetchResponse(200, null, "text/plain", stream("arrived")));

        String output = HostFetchTools.handleFetch(ALLOWED, fetcher, args("url", "https://github.com/o/n"));

        assertTrue(output.startsWith("status: 200"), output);
        assertTrue(redirectBody.closed, "the redirect's body is closed instead of left holding a connection");
    }

    @Test
    void anErrorStatusReleasesTheResponseBodyItDoesNotRead() {
        TrackingStream errorBody = new TrackingStream("not found");
        FakeFetcher fetcher = new FakeFetcher(
                new HostFetchTools.FetchResponse(404, null, "text/plain", errorBody));

        String output = HostFetchTools.handleFetch(ALLOWED, fetcher, args("url", "https://github.com/o/n"));

        assertTrue(output.contains("answered HTTP 404"), output);
        assertTrue(errorBody.closed, "an error body is closed instead of left holding a connection");
    }

    /** A body that records whether it was closed, which is the whole point of the leak test. */
    private static final class TrackingStream extends ByteArrayInputStream {
        private volatile boolean closed;

        TrackingStream(String text) {
            super(text.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class FakeFetcher implements HostFetchTools.Fetcher {
        private final List<HostFetchTools.FetchResponse> responses;
        private final List<URI> requested = new ArrayList<>();

        FakeFetcher(HostFetchTools.FetchResponse... responses) {
            this.responses = List.of(responses);
        }

        @Override
        public HostFetchTools.FetchResponse fetch(URI uri, Duration timeout) {
            requested.add(uri);
            int index = Math.min(requested.size() - 1, responses.size() - 1);
            return responses.get(index);
        }
    }
}

package com.agent.app.tools;

import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * Read-only views of the run workspace that run on the harness host, so the model can find its way
 * around a repository without shelling out to {@code ls} or {@code grep} in the sandbox:
 * {@code list_files} walks the tree and {@code search_text} reads the files in it.
 *
 * <p>Both start from a path inside the workspace resolved by {@link WorkspaceManager}, so
 * {@code ../} and a symlink pointing out of the workspace are refused the same way {@code read_file}
 * refuses them. Neither tool follows a symlink while walking, and neither writes anything.
 */
public final class WorkspaceScanTools {

    public static final String LIST_TOOL = "list_files";
    public static final String SEARCH_TOOL = "search_text";

    static final int DEFAULT_MAX_ENTRIES = 500;
    static final int HARD_MAX_ENTRIES = 2_000;
    static final int DEFAULT_MAX_DEPTH = 8;
    static final int HARD_MAX_DEPTH = 32;
    static final int DEFAULT_MAX_RESULTS = 100;
    static final int HARD_MAX_RESULTS = 500;
    static final int MAX_LINE_CHARS = 400;
    static final int MAX_SEARCH_OUTPUT_CHARS = 60_000;
    static final long MAX_SEARCH_FILE_BYTES = 2_000_000L;

    /**
     * Directories the walk never enters: version control, installed packages, and the build output
     * of Maven, Gradle, npm, Python and friends. A repository's own sources are never in these.
     */
    static final Set<String> SKIPPED_DIRECTORIES = Set.of(
            ".git", ".hg", ".svn",
            "node_modules",
            "target", "build", "dist", "out", "bin", "obj", "coverage",
            ".gradle", ".mvn",
            ".venv", "venv", "__pycache__", ".pytest_cache", ".mypy_cache",
            ".next", ".nuxt", ".turbo"
    );

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private WorkspaceScanTools() {}

    public static List<Tool> createAll(WorkspaceManager workspaces) {
        Objects.requireNonNull(workspaces, "workspaces must not be null");
        return List.of(
                listFilesTool(workspaces),
                searchTextTool(workspaces)
        );
    }

    public static void registerAll(ToolRegistry registry, WorkspaceManager workspaces) {
        for (Tool tool : createAll(workspaces)) {
            registry.register(tool);
        }
    }

    private static Tool listFilesTool(WorkspaceManager workspaces) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("path")
                .put("type", "string")
                .put("description", "Directory to walk, relative to /workspace. Defaults to the workspace root.");
        props.putObject("glob")
                .put("type", "string")
                .put("description", "Optional filter: a glob such as *.java, src/**/*.java, or a bare suffix "
                        + "such as .py. A pattern without a slash matches the file name anywhere under the path.");
        props.putObject("max_depth")
                .put("type", "integer")
                .put("description", "How many directory levels below path to walk. Default "
                        + DEFAULT_MAX_DEPTH + ", capped at " + HARD_MAX_DEPTH + ".");
        props.putObject("max_entries")
                .put("type", "integer")
                .put("description", "How many entries to return before stopping. Default "
                        + DEFAULT_MAX_ENTRIES + ", capped at " + HARD_MAX_ENTRIES + ".");
        schema.putArray("required");
        schema.put("additionalProperties", false);

        return new Tool(
                LIST_TOOL,
                "Lists files and directories in the run workspace without starting a container. Skips version "
                        + "control and build output (" + String.join(", ", sortedSkips()) + "). Returns one path per "
                        + "line, relative to path, with a trailing / on directories, sorted, and a marker when the "
                        + "list is cut at max_entries.",
                schema,
                (ctx, args) -> handleList(workspaces, ctx, args)
        );
    }

    private static Tool searchTextTool(WorkspaceManager workspaces) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("query")
                .put("type", "string")
                .put("description", "Text to look for. A literal substring unless regex is true.");
        props.putObject("regex")
                .put("type", "boolean")
                .put("description", "false (default) treats query as a literal string; true treats it as a Java "
                        + "regular expression.");
        props.putObject("case_sensitive")
                .put("type", "boolean")
                .put("description", "true (default) matches case-sensitively; false ignores case.");
        props.putObject("path")
                .put("type", "string")
                .put("description", "Directory to search, relative to /workspace. Defaults to the workspace root.");
        props.putObject("glob")
                .put("type", "string")
                .put("description", "Optional filter on the files searched: a glob such as *.java or src/**/*.java, "
                        + "or a bare suffix such as .py.");
        props.putObject("max_results")
                .put("type", "integer")
                .put("description", "How many matching lines to return before stopping. Default "
                        + DEFAULT_MAX_RESULTS + ", capped at " + HARD_MAX_RESULTS + ".");
        schema.putArray("required").add("query");
        schema.put("additionalProperties", false);

        return new Tool(
                SEARCH_TOOL,
                "Searches file contents across the run workspace without starting a container and returns one "
                        + "matching line per result as path:line: text. The query is a literal substring by default; "
                        + "set regex=true to use a Java regular expression. Matching is case-sensitive unless "
                        + "case_sensitive is false. Skips binary files, files over " + (MAX_SEARCH_FILE_BYTES / 1_000_000)
                        + " MB, version control and build output (" + String.join(", ", sortedSkips()) + "), and "
                        + "stops at max_results with a marker that says it did.",
                schema,
                (ctx, args) -> handleSearch(workspaces, ctx, args)
        );
    }

    static String handleSearch(WorkspaceManager workspaces, Tool.Context ctx, JsonNode args) {
        String query = args.path("query").asText("");
        if (query.isEmpty()) {
            return "Error: 'query' must not be empty";
        }
        boolean regex = args.path("regex").asBoolean(false);
        boolean caseSensitive = !args.hasNonNull("case_sensitive") || args.path("case_sensitive").asBoolean(true);
        Pattern pattern;
        try {
            pattern = Pattern.compile(
                    regex ? query : Pattern.quote(query),
                    caseSensitive ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        } catch (PatternSyntaxException e) {
            return "Error: invalid regex: " + e.getDescription();
        }

        String rawPath = args.path("path").asText(".").trim();
        if (rawPath.isEmpty()) {
            rawPath = ".";
        }
        Path start;
        try {
            start = resolveTarget(workspaces, ctx, rawPath);
        } catch (RuntimeException e) {
            return "Error: " + e.getMessage();
        }
        if (!Files.exists(start)) {
            return "Error: directory not found in the workspace: " + rawPath;
        }
        if (!Files.isDirectory(start)) {
            return "Error: not a directory: " + rawPath;
        }

        String glob = args.path("glob").asText("").trim();
        Predicate<String> filter;
        try {
            filter = compileGlob(glob);
        } catch (RuntimeException e) {
            return "Error: invalid glob '" + glob + "': " + e.getMessage();
        }
        int maxResults = intArg(args, "max_results", DEFAULT_MAX_RESULTS, 1, HARD_MAX_RESULTS);

        List<Match> matches = new ArrayList<>();
        int[] unreadable = {0};
        boolean[] truncated = {false};
        int[] chars = {0};
        try {
            walkSorted(start, HARD_MAX_DEPTH, new SortedVisitor() {
                @Override
                public Walk file(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile()) {
                        return Walk.CONTINUE;
                    }
                    String relative = relative(start, file);
                    if (filter != null && !filter.test(relative)) {
                        return Walk.CONTINUE;
                    }
                    if (attrs.size() > MAX_SEARCH_FILE_BYTES) {
                        return Walk.CONTINUE;
                    }
                    try {
                        if (WorkspaceFileTools.looksBinary(file)) {
                            return Walk.CONTINUE;
                        }
                    } catch (IOException e) {
                        unreadable[0]++;
                        return Walk.CONTINUE;
                    }
                    try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                        String line;
                        int lineNumber = 0;
                        while ((line = reader.readLine()) != null) {
                            lineNumber++;
                            if (!pattern.matcher(line).find()) {
                                continue;
                            }
                            Match match = new Match(relative, lineNumber, clip(line));
                            matches.add(match);
                            chars[0] += match.rendered().length() + 1;
                            if (matches.size() > maxResults || chars[0] > MAX_SEARCH_OUTPUT_CHARS) {
                                truncated[0] = true;
                                return Walk.STOP;
                            }
                        }
                    } catch (IOException e) {
                        unreadable[0]++;
                    }
                    return Walk.CONTINUE;
                }

                @Override
                public void failed(Path path, IOException e) {
                    unreadable[0]++;
                }
            });
        } catch (IOException e) {
            return "Error: could not search " + rawPath + ": " + e.getMessage();
        }

        // The walk is in name order, but the answer is sorted on the path as well: the order the
        // file system hands entries back in is not the same on every machine, and a result list
        // that follows it is a result list that changes when the tree moves to another disk.
        matches.sort(Comparator.comparing(Match::path).thenComparingInt(Match::lineNumber));

        String where = filter == null ? rawPath : rawPath + " (glob '" + glob + "')";
        if (matches.isEmpty()) {
            String note = unreadable[0] == 0 ? "" : " (" + unreadable[0] + " file(s) could not be read)";
            return "No matches for '" + query + "' under " + where + note;
        }

        StringBuilder out = new StringBuilder();
        int written = 0;
        for (Match match : matches) {
            if (written == maxResults) {
                truncated[0] = true;
                break;
            }
            out.append(match.rendered()).append('\n');
            written++;
        }
        if (truncated[0]) {
            out.append("...[truncated at ").append(written)
                    .append(" matches; narrow path or glob, or make the query more specific]");
        }
        return trimTrailingNewline(out);
    }

    /** One entry per line, with no newline after the last one, so the result reads as a list. */
    static String trimTrailingNewline(StringBuilder out) {
        if (out.length() > 0 && out.charAt(out.length() - 1) == '\n') {
            out.setLength(out.length() - 1);
        }
        return out.toString();
    }

    /** Cuts one very long line so a single minified file cannot fill the whole result. */
    static String clip(String line) {
        if (line.length() <= MAX_LINE_CHARS) {
            return line;
        }
        return line.substring(0, MAX_LINE_CHARS) + "...[line truncated]";
    }

    static String handleList(WorkspaceManager workspaces, Tool.Context ctx, JsonNode args) {
        String rawPath = args.path("path").asText(".").trim();
        if (rawPath.isEmpty()) {
            rawPath = ".";
        }
        Path start;
        try {
            start = resolveTarget(workspaces, ctx, rawPath);
        } catch (RuntimeException e) {
            return "Error: " + e.getMessage();
        }
        if (!Files.exists(start)) {
            return "Error: directory not found in the workspace: " + rawPath;
        }
        if (!Files.isDirectory(start)) {
            return "Error: not a directory: " + rawPath;
        }

        String glob = args.path("glob").asText("").trim();
        Predicate<String> filter;
        try {
            filter = compileGlob(glob);
        } catch (RuntimeException e) {
            return "Error: invalid glob '" + glob + "': " + e.getMessage();
        }

        int maxDepth = intArg(args, "max_depth", DEFAULT_MAX_DEPTH, 1, HARD_MAX_DEPTH);
        int maxEntries = intArg(args, "max_entries", DEFAULT_MAX_ENTRIES, 1, HARD_MAX_ENTRIES);

        // Collected a little past what is returned so the answer can be sorted before it is cut,
        // and capped so a huge tree cannot fill memory before the cap is reached.
        int collectCap = Math.min(20_000, Math.max(5_000, maxEntries * 10));
        List<String> entries = new ArrayList<>();
        boolean[] capped = {false};
        boolean[] truncated = {false};
        try {
            walkSorted(start, maxDepth, new SortedVisitor() {
                @Override
                public Walk directory(Path dir, int depth) {
                    if (filter != null) {
                        return Walk.CONTINUE;
                    }
                    entries.add(relative(start, dir) + "/");
                    return addCapped();
                }

                @Override
                public Walk file(Path file, BasicFileAttributes attrs) {
                    // A directory sitting exactly on the depth limit arrives here through
                    // directory(): it is listed with its slash and is not walked into.
                    String relative = relative(start, file);
                    if (filter != null && !filter.test(relative)) {
                        return Walk.CONTINUE;
                    }
                    entries.add(relative);
                    return addCapped();
                }

                @Override
                public void failed(Path path, IOException e) {
                    // An entry that cannot be read is left out of the listing, as it always was.
                }

                private Walk addCapped() {
                    if (entries.size() > collectCap) {
                        capped[0] = true;
                        return Walk.STOP;
                    }
                    return Walk.CONTINUE;
                }
            });
        } catch (IOException e) {
            return "Error: could not walk " + rawPath + ": " + e.getMessage();
        }
        truncated[0] = capped[0];

        if (entries.isEmpty()) {
            return filter == null
                    ? "Empty directory: " + rawPath
                    : "No files under " + rawPath + " match '" + glob + "'";
        }

        entries.sort(String::compareTo);
        StringBuilder out = new StringBuilder();
        int written = 0;
        for (String entry : entries) {
            if (written == maxEntries) {
                truncated[0] = true;
                break;
            }
            out.append(entry).append('\n');
            written++;
        }
        if (truncated[0]) {
            out.append("...[truncated at ").append(written)
                    .append(" entries; narrow path, glob or max_depth to see the rest]");
        }
        return trimTrailingNewline(out);
    }

    /** One matching line: the file it was found in, the line number and the clipped text. */
    private record Match(String path, int lineNumber, String text) {
        String rendered() {
            return path + ":" + lineNumber + ": " + text;
        }
    }

    /** What a walk should do with an entry once the visitor has looked at it. */
    private enum Walk { CONTINUE, STOP }

    private interface SortedVisitor {
        /** A directory that is about to be walked, at {@code depth}. */
        default Walk directory(Path dir, int depth) {
            return Walk.CONTINUE;
        }

        /** A non-directory entry. */
        Walk file(Path file, BasicFileAttributes attrs) throws IOException;

        /** An entry that could not be read. */
        default void failed(Path path, IOException e) {}
    }

    /**
     * Walks {@code start} one directory at a time, in name order, and never follows a symlink.
     *
     * <p>{@link Files#walkFileTree} hands back directory entries in whatever order the file system
     * keeps them: alphabetical on ext4, allocation order on APFS, and not the same twice on a
     * runner. A listing or a search that keeps that order answers differently on different machines
     * and, when a result is cut at a limit, cuts a different set. Sorting each directory by name
     * makes the walk, the answer and the cut the same everywhere.
     */
    private static void walkSorted(Path start, int maxDepth, SortedVisitor visitor) throws IOException {
        walkSorted(start, 0, maxDepth, visitor);
    }

    /** @return false when the visitor asked for the whole walk to stop */
    private static boolean walkSorted(Path dir, int depth, int maxDepth, SortedVisitor visitor)
            throws IOException {
        List<Path> children;
        try (Stream<Path> stream = Files.list(dir)) {
            children = stream
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            visitor.failed(dir, e);
            return true;
        }
        for (Path child : children) {
            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException e) {
                visitor.failed(child, e);
                continue;
            }
            if (attrs.isDirectory()) {
                if (SKIPPED_DIRECTORIES.contains(child.getFileName().toString())) {
                    continue;
                }
                Walk next = visitor.directory(child, depth + 1);
                if (next == Walk.STOP) {
                    return false;
                }
                if (next == Walk.CONTINUE && depth + 1 < maxDepth
                        && !walkSorted(child, depth + 1, maxDepth, visitor)) {
                    return false;
                }
            } else {
                if (visitor.file(child, attrs) == Walk.STOP) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Resolves {@code rawPath} inside the run workspace, exactly like the file tools do. */
    static Path resolveTarget(WorkspaceManager workspaces, Tool.Context ctx, String rawPath) {
        if (ctx != null && ctx.workspace() != null) {
            return workspaces.resolveInDirectory(ctx.workspace(), rawPath);
        }
        String runId = (ctx != null && ctx.runId() != null && !ctx.runId().isBlank())
                ? ctx.runId()
                : "unknown";
        return workspaces.resolvePath(runId, rawPath);
    }

    /**
     * Turns {@code glob} into a filter over paths relative to the directory being walked, or
     * {@code null} when there is no glob and everything matches. A pattern with no wildcard and no
     * slash is read as a suffix, so {@code .java} and {@code java} both mean "Java files".
     */
    static Predicate<String> compileGlob(String glob) {
        if (glob == null || glob.isBlank()) {
            return null;
        }
        String pattern = glob.trim();
        boolean wildcard = pattern.chars()
                .anyMatch(c -> c == '*' || c == '?' || c == '[' || c == '{');
        if (!wildcard && !pattern.contains("/")) {
            String suffix = pattern.startsWith(".") ? pattern : "." + pattern;
            return relative -> {
                String name = fileNameOf(relative);
                return name.equals(pattern) || name.endsWith(suffix);
            };
        }
        PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
        boolean nameOnly = !pattern.contains("/");
        return relative -> matcher.matches(Path.of(nameOnly ? fileNameOf(relative) : relative));
    }

    static int intArg(JsonNode args, String name, int fallback, int min, int max) {
        if (args == null || !args.hasNonNull(name)) {
            return fallback;
        }
        int value = args.path(name).asInt(fallback);
        return Math.max(min, Math.min(max, value));
    }

    static String relative(Path start, Path path) {
        String relative = start.relativize(path).toString().replace('\\', '/');
        return relative.isEmpty() ? "." : relative;
    }

    private static String fileNameOf(String relative) {
        int slash = relative.lastIndexOf('/');
        return slash < 0 ? relative : relative.substring(slash + 1);
    }

    private static List<String> sortedSkips() {
        return SKIPPED_DIRECTORIES.stream().sorted().toList();
    }
}

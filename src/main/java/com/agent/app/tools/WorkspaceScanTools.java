package com.agent.app.tools;

import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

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
                listFilesTool(workspaces)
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
        boolean[] truncated = {false};
        try {
            Files.walkFileTree(start, EnumSet.noneOf(FileVisitOption.class), maxDepth, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(start)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (SKIPPED_DIRECTORIES.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (filter == null) {
                        entries.add(relative(start, dir) + "/");
                        if (entries.size() > collectCap) {
                            truncated[0] = true;
                            return FileVisitResult.TERMINATE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    // A directory sitting exactly on the depth limit arrives here instead of in
                    // preVisitDirectory, so it still gets listed, with its slash, and is not walked.
                    boolean directory = attrs.isDirectory();
                    String relative = relative(start, file);
                    if (directory ? filter == null : filter == null || filter.test(relative)) {
                        entries.add(directory ? relative + "/" : relative);
                        if (entries.size() > collectCap) {
                            truncated[0] = true;
                            return FileVisitResult.TERMINATE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return "Error: could not walk " + rawPath + ": " + e.getMessage();
        }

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
        return out.toString();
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

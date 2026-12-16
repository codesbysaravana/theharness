package com.agent.app.tools;

import com.agent.app.workspace.WorkspaceManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Workspace-confined file tools ({@code read_file}, {@code write_file}, {@code edit_file}) that run
 * directly against the host volume without booting a sandbox container.
 */
public final class WorkspaceFileTools {

    static final int MAX_READ_LINES = 400;
    static final int MAX_OUTPUT_BYTES = 16_384;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private WorkspaceFileTools() {}

    public static List<Tool> createAll(WorkspaceManager workspaces) {
        Objects.requireNonNull(workspaces, "workspaces must not be null");
        return List.of(
                readFileTool(workspaces),
                writeFileTool(workspaces),
                editFileTool(workspaces)
        );
    }

    public static void registerAll(ToolRegistry registry, WorkspaceManager workspaces) {
        for (Tool tool : createAll(workspaces)) {
            registry.register(tool);
        }
    }

    private static Tool readFileTool(WorkspaceManager workspaces) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("path")
                .put("type", "string")
                .put("description", "File path relative to /workspace (e.g. src/app.py).");
        props.putObject("start_line")
                .put("type", "integer")
                .put("description", "Optional 1-based start line (inclusive).");
        props.putObject("end_line")
                .put("type", "integer")
                .put("description", "Optional 1-based end line (inclusive).");
        ArrayNode required = schema.putArray("required");
        required.add("path");
        schema.put("additionalProperties", false);

        return new Tool(
                "read_file",
                "Reads a UTF-8 text file directly from the run workspace without starting a container. "
                        + "Returns 1-based line-numbered content; use start_line/end_line for large files.",
                schema,
                (ctx, args) -> handleRead(workspaces, ctx, args)
        );
    }

    private static Tool writeFileTool(WorkspaceManager workspaces) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("path")
                .put("type", "string")
                .put("description", "File path relative to /workspace (parent directories are created automatically).");
        props.putObject("content")
                .put("type", "string")
                .put("description", "Full UTF-8 file contents to write.");
        ArrayNode required = schema.putArray("required");
        required.add("path");
        required.add("content");
        schema.put("additionalProperties", false);

        return new Tool(
                "write_file",
                "Creates or overwrites a UTF-8 file directly in the run workspace without starting a container.",
                schema,
                (ctx, args) -> handleWrite(workspaces, ctx, args)
        );
    }

    private static Tool editFileTool(WorkspaceManager workspaces) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("path")
                .put("type", "string")
                .put("description", "File path relative to /workspace.");
        props.putObject("target")
                .put("type", "string")
                .put("description", "Exact existing text to replace; must match uniquely once in the file.");
        props.putObject("replacement")
                .put("type", "string")
                .put("description", "Replacement text.");
        ArrayNode required = schema.putArray("required");
        required.add("path");
        required.add("target");
        required.add("replacement");
        schema.put("additionalProperties", false);

        return new Tool(
                "edit_file",
                "Performs an exact single-match string replacement in a UTF-8 workspace file without starting a container.",
                schema,
                (ctx, args) -> handleEdit(workspaces, ctx, args)
        );
    }

    private static String handleRead(WorkspaceManager workspaces, Tool.Context ctx, JsonNode args) {
        try {
            String rawPath = args.path("path").asText("");
            Path target = resolveTarget(workspaces, ctx, rawPath);
            if (!Files.exists(target)) {
                return "Error: file not found: " + rawPath;
            }
            if (Files.isDirectory(target)) {
                return "Error: path is a directory, not a file: " + rawPath;
            }
            if (looksBinary(target)) {
                return "Error: binary file cannot be read as text: " + rawPath;
            }

            int startLine = args.hasNonNull("start_line") ? args.path("start_line").asInt(1) : 1;
            int endLine = args.hasNonNull("end_line")
                    ? args.path("end_line").asInt(Integer.MAX_VALUE)
                    : Integer.MAX_VALUE;
            if (startLine < 1) {
                return "Error: start_line must be >= 1";
            }
            if (endLine < startLine) {
                return "Error: end_line must be >= start_line";
            }

            StringBuilder out = new StringBuilder();
            int totalLines = 0;
            int emittedLines = 0;
            boolean truncated = false;

            try (BufferedReader reader = Files.newBufferedReader(target, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    totalLines++;
                    if (totalLines < startLine || totalLines > endLine) {
                        continue;
                    }
                    if (emittedLines >= MAX_READ_LINES) {
                        truncated = true;
                        continue;
                    }
                    String formatted = totalLines + ": " + line + "\n";
                    if (out.length() + formatted.length() > MAX_OUTPUT_BYTES) {
                        truncated = true;
                        break;
                    }
                    out.append(formatted);
                    emittedLines++;
                }
            }

            if (totalLines == 0) {
                return "(empty file, 0 lines)";
            }
            if (startLine > totalLines) {
                return "Error: start_line " + startLine + " exceeds file length (" + totalLines + " lines)";
            }
            if (truncated) {
                out.append("...[truncated; total_lines=").append(totalLines).append("]");
            }
            return out.toString();
        } catch (Exception e) {
            return "Error reading file: " + e.getMessage();
        }
    }

    private static String handleWrite(WorkspaceManager workspaces, Tool.Context ctx, JsonNode args) {
        try {
            String rawPath = args.path("path").asText("");
            if (!args.has("content") || args.get("content").isNull()) {
                return "Error: 'content' must be provided";
            }
            String content = args.path("content").asText();
            Path target = resolveTarget(workspaces, ctx, rawPath);
            if (Files.isDirectory(target)) {
                return "Error: path is a directory: " + rawPath;
            }
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            Files.write(target, bytes);
            long lineCount = content.isEmpty() ? 0 : content.lines().count();
            return "Wrote " + bytes.length + " bytes (" + lineCount + " lines) to " + rawPath;
        } catch (Exception e) {
            return "Error writing file: " + e.getMessage();
        }
    }

    private static String handleEdit(WorkspaceManager workspaces, Tool.Context ctx, JsonNode args) {
        try {
            String rawPath = args.path("path").asText("");
            String targetText = args.path("target").asText("");
            if (targetText.isEmpty()) {
                return "Error: 'target' must not be empty";
            }
            if (!args.has("replacement") || args.get("replacement").isNull()) {
                return "Error: 'replacement' must be provided";
            }
            String replacement = args.path("replacement").asText();

            Path file = resolveTarget(workspaces, ctx, rawPath);
            if (!Files.exists(file) || Files.isDirectory(file)) {
                return "Error: file not found: " + rawPath;
            }
            String current = Files.readString(file, StandardCharsets.UTF_8);
            int firstIdx = current.indexOf(targetText);
            if (firstIdx < 0) {
                return "Error: target text not found in " + rawPath;
            }
            int secondIdx = current.indexOf(targetText, firstIdx + targetText.length());
            if (secondIdx >= 0) {
                return "Error: target text matched multiple times in " + rawPath + "; include more context";
            }

            String updated = current.substring(0, firstIdx)
                    + replacement
                    + current.substring(firstIdx + targetText.length());
            Files.writeString(file, updated, StandardCharsets.UTF_8);
            return "Edited " + rawPath;
        } catch (Exception e) {
            return "Error editing file: " + e.getMessage();
        }
    }

    private static Path resolveTarget(WorkspaceManager workspaces, Tool.Context ctx, String rawPath) {
        if (ctx != null && ctx.workspace() != null) {
            return workspaces.resolveInDirectory(ctx.workspace(), rawPath);
        }
        String runId = (ctx != null && ctx.runId() != null && !ctx.runId().isBlank())
                ? ctx.runId()
                : "unknown";
        return workspaces.resolvePath(runId, rawPath);
    }

    /** True when the first 8 KB hold a NUL byte, which is how a text tool spots a binary file. */
    static boolean looksBinary(Path file) throws IOException {
        byte[] probe = new byte[Math.min(8192, (int) Math.min(Files.size(file), 8192L))];
        if (probe.length == 0) {
            return false;
        }
        try (var in = Files.newInputStream(file)) {
            int n = in.read(probe);
            for (int i = 0; i < n; i++) {
                if (probe[i] == 0) {
                    return true;
                }
            }
        }
        return false;
    }
}

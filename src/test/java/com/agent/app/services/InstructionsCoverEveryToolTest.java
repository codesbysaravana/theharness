package com.agent.app.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.tools.DockerCommandTool;
import com.agent.app.tools.HostFetchTools;
import com.agent.app.tools.SandboxExecutor;
import com.agent.app.tools.SandboxSpec;
import com.agent.app.tools.Tool;
import com.agent.app.tools.ToolRegistry;
import com.agent.app.tools.WorkspaceFileTools;
import com.agent.app.tools.WorkspaceGitTools;
import com.agent.app.tools.WorkspaceScanTools;
import com.agent.app.workspace.WorkspaceManager;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The system text names the tools it wants used, and nothing links that text to the registry, so a tool
 * added or renamed without touching the text is a silent lie to the model. This fails when that happens.
 *
 * <p>The registry is built from the same factories {@code App.main} registers, which is the one thing
 * this test cannot see for itself: a new factory added to App has to be added here too, and the count
 * assertion below is what makes forgetting that loud rather than quiet.
 */
class InstructionsCoverEveryToolTest {

    private static final int TOOLS_REGISTERED_BY_APP = 12;

    @Test
    void everyRegisteredToolIsNamedInTheInstructions(@TempDir Path workspaceRoot) {
        ToolRegistry registry = registry(workspaceRoot);

        List<String> missing = new ArrayList<>();
        for (String name : names(registry)) {
            if (!LLMService.INSTRUCTIONS.contains(name)) {
                missing.add(name);
            }
        }

        assertTrue(missing.isEmpty(),
                "these tools are registered but never named in LLMService.INSTRUCTIONS, so the model is told "
                        + "nothing about them: " + missing);
        assertEquals(TOOLS_REGISTERED_BY_APP, names(registry).size(),
                "the registry this test builds has drifted from the one App registers: add the new factory "
                        + "here as well, then name its tools in LLMService.INSTRUCTIONS");
    }

    private static ToolRegistry registry(Path workspaceRoot) {
        WorkspaceManager workspaces = new WorkspaceManager(workspaceRoot);
        SandboxExecutor executor = new SandboxExecutor() {
            @Override
            public ExecutionResult execute(Request request) {
                return new ExecutionResult(0, "", false);
            }

            @Override
            public void release(String runId) {}

            @Override
            public int sweepOrphans(Set<String> liveRunIds) {
                return 0;
            }
        };

        ToolRegistry registry = new ToolRegistry();
        registry.register(new Tool("get_current_time", "Returns the current server date and time with timezone.",
                null, argsNode -> "now"));
        WorkspaceFileTools.registerAll(registry, workspaces);
        WorkspaceScanTools.registerAll(registry, workspaces);
        WorkspaceGitTools.registerAll(registry, workspaces);
        for (Tool hostTool : HostFetchTools.createAll(workspaces)) {
            registry.register(hostTool);
        }
        registry.register(DockerCommandTool.create(SandboxSpec.defaults(), executor, workspaces));
        return registry;
    }

    /** The registry has no name list, and the instructions are what a model sees, so ask it as JSON. */
    private static List<String> names(ToolRegistry registry) {
        List<String> names = new ArrayList<>();
        registry.toToolsJson(new com.fasterxml.jackson.databind.ObjectMapper())
                .forEach(node -> names.add(node.path("name").asText()));
        return names;
    }
}

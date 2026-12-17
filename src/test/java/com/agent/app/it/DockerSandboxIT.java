package com.agent.app.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.tools.DockerSandboxExecutor;
import com.agent.app.tools.SandboxExecutor;
import com.agent.app.tools.SandboxSpec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The one test that starts a real container.
 *
 * <p>Every other Docker test asserts command lines against a fake executor, so a broken
 * {@code sandbox/Dockerfile} or a Docker version that rejects a flag only shows up on a machine with
 * Docker. This one builds the image, runs a command in it, and checks the three things the image
 * promises: it exits clean, it prints what it ran, and it runs as the unprivileged uid the workspace
 * mount was set up for.
 *
 * <p>It is named {@code *IT} and lives under the {@code docker-it} profile, so {@code mvn test} stays
 * fast and needs no Docker. Run it with {@code mvn -Pdocker-it verify}.
 */
class DockerSandboxIT {

    private static final String IMAGE = SandboxSpec.DEFAULT_IMAGE;
    private static final int SANDBOX_UID = 1000;

    @BeforeAll
    static void buildTheImageIfItIsMissing() throws Exception {
        boolean present = docker("image", "inspect", IMAGE).exitCode() == 0;
        if (present) {
            return;
        }
        Result built = docker("build", "-t", IMAGE, "sandbox/");
        assertEquals(0, built.exitCode, "docker build failed:\n" + built.output);
    }

    @AfterAll
    static void removeTheImage() {
        docker("image", "rm", "-f", IMAGE);
    }

    @Test
    void runsACommandAsTheSandboxUserInsideARealContainer(@TempDir Path workspaceRoot) throws Exception {
        Files.createDirectories(workspaceRoot);
        SandboxSpec spec = new SandboxSpec(IMAGE, "none", "512m", "1.0", 128, workspaceRoot);
        try (DockerSandboxExecutor executor = new DockerSandboxExecutor(spec, Duration.ofSeconds(30))) {
            SandboxExecutor.ExecutionResult result = executor.execute(SandboxExecutor.Request.of(
                    "run-it",
                    workspaceRoot,
                    "echo hi && id -u",
                    Duration.ofSeconds(60)
            ));

            assertEquals(0, result.exitCode(), "exit code, output was:\n" + result.output());
            assertTrue(result.output().contains("hi"), "the command's output, was:\n" + result.output());
            assertEquals(String.valueOf(SANDBOX_UID), result.output().lines()
                            .filter(line -> !line.isBlank())
                            .reduce((first, second) -> second)
                            .orElse(""),
                    "the container must run as the uid the workspace mount is set up for, output was:\n"
                            + result.output());
        }
    }

    /**
     * A command that is still running when the process docker watches exits loses everything it prints
     * after that point, and its exit code, without saying so. That is what a bare {@code setsid} did
     * here: docker exec starts the process as a process group leader, setsid forked, the parent exited
     * 0 at once, and the tool reported success while the command ran on. The marker below is printed
     * after the sleep, which is past the point the old command line gave up on, and the command's own
     * exit code has to survive the same trip.
     */
    @Test
    void keepsWhatACommandPrintsAfterItSleepsInARealContainer(@TempDir Path workspaceRoot) throws Exception {
        Files.createDirectories(workspaceRoot);
        SandboxSpec spec = new SandboxSpec(IMAGE, "none", "512m", "1.0", 128, workspaceRoot);
        try (DockerSandboxExecutor executor = new DockerSandboxExecutor(spec, Duration.ofSeconds(30))) {
            SandboxExecutor.ExecutionResult result = executor.execute(SandboxExecutor.Request.of(
                    "run-it-slow",
                    workspaceRoot,
                    "sleep 4; echo late-marker; exit 3",
                    Duration.ofSeconds(60)
            ));

            assertFalse(result.timedOut(), "the harness's own timeout fired, output was:\n" + result.output());
            assertTrue(result.output().contains("late-marker"),
                    "output printed after the command slept was dropped, output was:\n" + result.output());
            assertEquals(3, result.exitCode(),
                    "the command's own exit code, output was:\n" + result.output());
        }
    }

    private record Result(int exitCode, String output) {}

    private static Result docker(String... args) {
        try {
            List<String> command = new java.util.ArrayList<>(List.of("docker"));
            command.addAll(List.of(args));
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            return new Result(process.waitFor(), output);
        } catch (Exception e) {
            throw new IllegalStateException("could not run docker: " + e.getMessage(), e);
        }
    }
}

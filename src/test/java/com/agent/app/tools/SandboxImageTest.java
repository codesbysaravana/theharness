package com.agent.app.tools;

import com.agent.app.tools.SandboxExecutor.ExecutionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxImageTest {

    private static final String IMAGE = "theharness-sandbox:latest";

    @TempDir
    Path tempDir;

    /** A docker that reports the image present only once something made it present. */
    private static final class FakeDocker implements SandboxImage.Docker {
        final List<List<String>> commands = new ArrayList<>();
        final AtomicBoolean imagePresent;
        boolean loadWorks = true;
        boolean buildWorks = true;

        FakeDocker(boolean imagePresent) {
            this.imagePresent = new AtomicBoolean(imagePresent);
        }

        @Override
        public ExecutionResult run(List<String> command, java.time.Duration timeout) {
            commands.add(command);
            switch (command.get(1)) {
                case "image":
                    return imagePresent.get()
                            ? new ExecutionResult(0, "[]", false)
                            : new ExecutionResult(1, "Error: No such image", false);
                case "load":
                    if (loadWorks) {
                        imagePresent.set(true);
                        return new ExecutionResult(0, "Loaded image: " + IMAGE, false);
                    }
                    return new ExecutionResult(1, "open " + command.get(3) + ": no such file", false);
                case "build":
                    if (buildWorks) {
                        imagePresent.set(true);
                        return new ExecutionResult(0, "Successfully tagged " + IMAGE, false);
                    }
                    return new ExecutionResult(1, "ERROR: failed to solve", false);
                default:
                    return new ExecutionResult(0, "ok", false);
            }
        }
    }

    private Path store() throws Exception {
        Path store = tempDir.resolve("store");
        Files.createDirectories(store);
        return store;
    }

    private Path buildDir() throws Exception {
        Path dir = tempDir.resolve("sandbox");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("Dockerfile"), "FROM debian:bookworm-slim\n");
        return dir;
    }

    @Test
    void anImageAlreadyOnTheBoxCostsOneInspectAndNothingElse() throws Exception {
        FakeDocker docker = new FakeDocker(true);

        SandboxImage.Outcome outcome = SandboxImage.ensure(IMAGE, store(), buildDir(), docker);

        assertTrue(outcome.how().contains("already on the box"));
        assertEquals(1, docker.commands.size());
        assertEquals(List.of("docker", "image", "inspect", IMAGE), docker.commands.get(0));
    }

    @Test
    void aTarballInTheStoreIsLoadedInsteadOfBuilt() throws Exception {
        FakeDocker docker = new FakeDocker(false);
        Path store = store();
        Path tarball = store.resolve(SandboxImage.fileNameFor(IMAGE));
        Files.writeString(tarball, "not really a tarball");

        SandboxImage.Outcome outcome = SandboxImage.ensure(IMAGE, store, buildDir(), docker);

        assertTrue(outcome.how().contains("loaded from"));
        assertEquals(List.of("docker", "load", "-i", tarball.toString()), docker.commands.get(1));
        assertFalse(docker.commands.stream().anyMatch(cmd -> "build".equals(cmd.get(1))));
    }

    @Test
    void withNoTarballItBuildsFromTheDockerfile() throws Exception {
        FakeDocker docker = new FakeDocker(false);
        Path buildDir = buildDir();

        SandboxImage.Outcome outcome = SandboxImage.ensure(IMAGE, store(), buildDir, docker);

        assertTrue(outcome.how().contains("built from"));
        assertEquals(List.of("docker", "build", "-t", IMAGE, buildDir.toString()), docker.commands.get(1));
    }

    @Test
    void aBrokenTarballFallsThroughToABuild() throws Exception {
        FakeDocker docker = new FakeDocker(false);
        docker.loadWorks = false;
        Path store = store();
        Files.writeString(store.resolve(SandboxImage.fileNameFor(IMAGE)), "broken");

        SandboxImage.Outcome outcome = SandboxImage.ensure(IMAGE, store, buildDir(), docker);

        assertTrue(outcome.how().contains("built from"));
    }

    @Test
    void aFailedBuildSaysWhatItTried() throws Exception {
        FakeDocker docker = new FakeDocker(false);
        docker.buildWorks = false;

        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> SandboxImage.ensure(IMAGE, store(), buildDir(), docker));

        assertTrue(error.getMessage().contains(IMAGE));
        assertTrue(error.getMessage().contains("failed to solve"));
    }

    @Test
    void nothingToLoadAndNothingToBuildIsAnErrorThatNamesTheImage() throws Exception {
        FakeDocker docker = new FakeDocker(false);

        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> SandboxImage.ensure(IMAGE, store(), tempDir.resolve("no-such-dir"), docker));

        assertTrue(error.getMessage().contains(IMAGE));
        assertTrue(error.getMessage().contains("not on the box"));
        assertFalse(docker.commands.stream().anyMatch(cmd -> "build".equals(cmd.get(1))));
    }

    @Test
    void theTarballNameSurvivesARegistryAndATag() {
        assertEquals("ghcr.io_codesbysaravana_theharness-sandbox_1.2.tar",
                SandboxImage.fileNameFor("ghcr.io/codesbysaravana/theharness-sandbox:1.2"));
    }
}

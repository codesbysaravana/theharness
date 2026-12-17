package com.agent.app.tools;

import com.agent.app.tools.SandboxExecutor.ExecutionResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * Puts the sandbox image on the box before the first container is asked for, in the cheapest order:
 * use the copy that is already there, else load a prebuilt tarball from the local image store, else
 * build it from {@code sandbox/}. Building is the slow path and the only one that needs the build
 * context, so a box that has the store mounted never builds at all.
 *
 * <p>Nothing here talks to a registry. The image is built ahead of time by {@code sandbox/build.sh},
 * which tags it by the content of {@code sandbox/} and can write the tarball this class loads.
 */
public final class SandboxImage {

    @FunctionalInterface
    public interface Docker {
        ExecutionResult run(List<String> command, Duration timeout) throws IOException, InterruptedException;
    }

    /** What {@link #ensure} did, in the order it says: the image was already there, loaded or built. */
    public record Outcome(String image, String how, long elapsedMs) {
        public String describe() {
            return "sandbox image " + image + " " + how + " (" + elapsedMs + " ms)";
        }
    }

    static final Duration INSPECT_TIMEOUT = Duration.ofSeconds(20);
    static final Duration LOAD_TIMEOUT = Duration.ofMinutes(3);
    static final Duration BUILD_TIMEOUT = Duration.ofMinutes(20);

    private SandboxImage() {
    }

    /**
     * @param image    the tag every container will be created from
     * @param storeDir the local image store, or null to skip it
     * @param buildDir the directory holding the Dockerfile, or null to skip building
     */
    public static Outcome ensure(String image, Path storeDir, Path buildDir, Docker docker) {
        long start = System.nanoTime();
        if (present(image, docker)) {
            return new Outcome(image, "was already on the box", elapsedMs(start));
        }

        Path tarball = storeDir == null ? null : storeDir.resolve(fileNameFor(image));
        if (tarball != null && Files.isRegularFile(tarball)) {
            ExecutionResult load;
            try {
                load = docker.run(List.of("docker", "load", "-i", tarball.toString()), LOAD_TIMEOUT);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while loading " + image + " from " + tarball, e);
            } catch (IOException e) {
                throw new IllegalStateException("could not run docker load for " + tarball + ": " + e.getMessage(), e);
            }
            if (load.exitCode() == 0 && present(image, docker)) {
                return new Outcome(image, "loaded from " + tarball, elapsedMs(start));
            }
            if (load.exitCode() == 0) {
                throw new IllegalStateException(tarball + " loaded, but " + image
                        + " is still not on the box; the tarball holds a different tag");
            }
            // A broken or partial tarball is not the end of the road: fall through to a build.
            System.out.println("WARNING: docker load of " + tarball + " failed: " + oneLine(load.output()));
        }

        if (buildDir != null && Files.isRegularFile(buildDir.resolve("Dockerfile"))) {
            ExecutionResult build;
            try {
                build = docker.run(List.of("docker", "build", "-t", image, buildDir.toString()), BUILD_TIMEOUT);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while building " + image, e);
            } catch (IOException e) {
                throw new IllegalStateException("could not run docker build for " + image + ": " + e.getMessage(), e);
            }
            if (build.exitCode() == 0 && present(image, docker)) {
                return new Outcome(image, "built from " + buildDir, elapsedMs(start));
            }
            throw new IllegalStateException("docker build of " + image + " from " + buildDir
                    + " failed: " + oneLine(build.output()));
        }

        throw new IllegalStateException("sandbox image " + image + " is not on the box, there is no "
                + (tarball == null ? "image store" : tarball.toString())
                + " to load, and no Dockerfile in " + (buildDir == null ? "the build directory" : buildDir.toString()));
    }

    /** The tarball name {@code sandbox/build.sh --save} writes for one image tag. */
    public static String fileNameFor(String image) {
        return image.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "_") + ".tar";
    }

    private static boolean present(String image, Docker docker) {
        try {
            return docker.run(List.of("docker", "image", "inspect", image), INSPECT_TIMEOUT).exitCode() == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static String oneLine(String output) {
        if (output == null) {
            return "";
        }
        String flat = output.trim().replaceAll("\\s+", " ");
        return flat.length() > 400 ? flat.substring(0, 400) + "..." : flat;
    }
}

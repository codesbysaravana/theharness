package com.agent.app.tools;

import com.agent.app.config.Config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * What a sandbox container is given on top of its resource limits: a seccomp profile, a read-only
 * root filesystem with the few writable paths a build actually needs, and an AppArmor profile.
 *
 * <p>The three are one object because they are one decision. A read-only root without a tmpfs for
 * {@code /tmp} breaks every tool that wants a scratch file; a seccomp profile that is configured but
 * missing turns into a container that starts unconfined. Resolving them together lets the harness
 * refuse to start rather than run a sandbox that is quietly softer than it says it is.
 *
 * <p>The Docker backend passes {@link #dockerFlags()} to {@code docker run}; the Kubernetes backend
 * turns the same fields into a pod security context.
 */
public record SandboxHardening(String seccompProfile, String appArmorProfile, boolean readOnlyRoot, int uid) {

    /** The value that turns a profile off. The only spelling accepted for "none". */
    public static final String UNCONFINED = "unconfined";

    /**
     * The writable paths inside a read-only root. They are tmpfs, so they cost memory and not disk, and
     * they are gone when the container is: only {@code /workspace} outlives a run.
     */
    public static final List<String> TMPFS_MOUNTS = List.of(
            "/tmp:rw,nosuid,nodev,size=256m",
            "/run:rw,nosuid,nodev,size=16m",
            "/var/tmp:rw,nosuid,nodev,size=64m"
    );

    public SandboxHardening {
        seccompProfile = seccompProfile == null || seccompProfile.isBlank() ? null : seccompProfile.trim();
        appArmorProfile = appArmorProfile == null || appArmorProfile.isBlank() ? null : appArmorProfile.trim();
        if (uid < 1) {
            throw new IllegalArgumentException("uid must be at least 1");
        }
    }

    /** The hardening the harness runs with, from the environment. */
    public static SandboxHardening fromConfig() {
        return new SandboxHardening(
                Config.getSandboxSeccompProfile(),
                Config.getSandboxAppArmorProfile(),
                Config.isSandboxReadOnlyRoot(),
                Config.getSandboxUid()
        );
    }

    /**
     * Nothing beyond what the image already has: a writable root, no seccomp profile, no AppArmor
     * profile. For tests that build a command line and for nothing else.
     */
    public static SandboxHardening none() {
        return new SandboxHardening(null, null, false, 1000);
    }

    /**
     * The flags {@code docker run} needs for this hardening, in the order they are written.
     *
     * <p>{@code --read-only} comes with a tmpfs for every path a compiler, a package manager or git
     * wants to write outside the workspace, and the home directory gets one too: the image runs as
     * uid 1000 with {@code HOME=/home/agent}, so {@code git config --global} and an npm cache need it.
     */
    public List<String> dockerFlags() {
        List<String> flags = new ArrayList<>();
        if (readOnlyRoot) {
            flags.add("--read-only");
            for (String mount : TMPFS_MOUNTS) {
                flags.add("--tmpfs");
                flags.add(mount);
            }
            flags.add("--tmpfs");
            flags.add("/home/agent:rw,nosuid,nodev,size=256m,mode=0700,uid=" + uid + ",gid=" + uid);
        }
        if (seccompProfile != null) {
            flags.add("--security-opt");
            flags.add("seccomp=" + seccompProfile);
        }
        if (appArmorProfile != null) {
            flags.add("--security-opt");
            flags.add("apparmor=" + appArmorProfile);
        }
        return List.copyOf(flags);
    }

    /**
     * Refuses to hand the container runtime a profile that is not there.
     *
     * <p>A seccomp path the daemon cannot open makes {@code docker run} fail with a message about the
     * profile, which is loud but arrives per run; a path that is silently dropped would be worse. This
     * runs at startup, so the harness does not come up pretending to be hardened.
     */
    public void validate() {
        if (seccompProfile == null) {
            return;
        }
        Path path = Path.of(seccompProfile);
        if (!Files.exists(path)) {
            throw new IllegalStateException(
                    "SANDBOX_SECCOMP_PROFILE points at " + path + ", which does not exist. Ship the "
                            + "profile, point SANDBOX_SECCOMP_PROFILE at it, or set "
                            + "SANDBOX_SECCOMP_PROFILE=unconfined to run the sandbox without one.");
        }
    }

    /**
     * Copies the profile the harness ships to the path a container runtime can see, when the two are
     * not the same file. The dind shape needs this: the profile lives in the harness image, and the
     * daemon in the sidecar cannot read the harness container's filesystem, only a volume both mount.
     */
    public SandboxHardening publishProfile(Path bundled) {
        Objects.requireNonNull(bundled, "bundled must not be null");
        if (seccompProfile == null || !Files.exists(bundled)) {
            return this;
        }
        Path target = Path.of(seccompProfile);
        if (Files.exists(target) || target.toAbsolutePath().normalize().equals(bundled.toAbsolutePath().normalize())) {
            return this;
        }
        try {
            Path parent = target.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.copy(bundled, target);
            System.out.println("Sandbox seccomp profile copied to " + target);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Could not copy the sandbox seccomp profile to " + target + ": " + e.getMessage(), e);
        }
        return this;
    }
}

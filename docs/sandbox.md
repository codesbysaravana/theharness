# The sandbox

One container per run: the image, the limits it is given, the tools that read and write the
workspace, and what it is not.

One container per run, started on the first `run_command`, removed when the run ends. `DockerCommandTool` and `SandboxSpec` hold all of it.

**The image.** `alpine:latest` could run `sh` and nothing else, which made the tool useless for real work, so the image is built from `sandbox/Dockerfile`: Debian bookworm slim with git, bash, curl, ripgrep, jq, build-essential, Python 3.11 and Node 18, running as uid 1000 (`agent`) with `/workspace` as the working directory.

```bash
docker build -t theharness-sandbox:latest sandbox/
```

**The limits.** Applied on `docker run`, every run:

| Flag | Default | Why |
| :--- | :--- | :--- |
| `--memory` / `--memory-swap` | `1g` / `1g` | One runaway process cannot take the host's memory, and swap is pinned to the same number so it cannot spill instead |
| `--cpus` | `1.0` | A busy loop gets one core, not all of them |
| `--pids-limit` | `256` | Stops a fork bomb from exhausting the host's process table |
| `--cap-drop ALL` | - | No `NET_RAW`, no `SYS_ADMIN`, no ability to mount or change ownership |
| `--security-opt no-new-privileges` | - | `setuid` binaries inside the image cannot raise privilege |
| `--init` | - | Child processes get reaped; without it a long run fills the container with zombies |
| `--network` | `none` | See below |

**The network is a choice, not a default.** It is `none`, so a command cannot reach the internet: no data leaves, and nothing can be pulled in. That also means `npm install` and `pip install` fail, which is exactly the kind of build a run often needs. Set `SANDBOX_NETWORK=bridge` when you want that, and the tool description changes with it so the model knows which world it is in. The point is that neither direction happens by accident.

**Getting content in without a network.** `fetch_url` and `git_clone` run on the harness host rather than in the container, so a run can read one public page or pull one public repository into `/workspace` while the sandbox stays on `--network none`. Both refuse any host that is not on `FETCH_ALLOWED_HOSTS`, and a redirect is checked the same way the first request is, so an allowed host cannot hand the fetch to one that is not allowed. Neither sends credentials, and git runs with the host's own git config kept out of it, so a private URL fails instead of reaching for a key that belongs to you. `git_clone` is shallow: depth 1, one branch, no tags, no submodules.

**Looking around without a shell.** `list_files` walks `/workspace` on the harness host and returns one path per line, relative to the directory you name, with a trailing `/` on directories and sorted. It stops at 8 levels and 500 entries by default and says in the output when it cut the list, so a big repository answers with a marker instead of a wall. It never enters `.git`, `node_modules` or the build output of Maven, Gradle, npm and Python.
`search_text` reads the files instead of listing them: one `path:line: text` result per match, a literal substring by default and a Java regular expression only when the call asks for one, the same directories and binary files skipped, and a stop at 100 results with a marker that says it stopped.

**Committing what a run did.** `git_commit` stages the paths it is handed, or takes whatever is already staged, and commits inside the repository the workspace holds. The author and committer are set on the command line to Saravana Priyan <c.saravanapriyan@gmail.com>, so a commit a run makes is never attributed to an agent, and the host's own git configuration is kept out of the command: no signing key, no credential helper, no hooks. It refuses when nothing is staged, and it never pushes: a commit stays in the workspace repository.

**Pushing what a run committed.** `git_push` sends one branch of the workspace repository to a remote, `origin` and the checked-out branch by default. It authenticates with the token in `GIT_PUSH_TOKEN` and refuses every push when that variable is unset. It also refuses when the remote's URL is not on `GIT_PUSH_ALLOWED_REMOTES`: the remote is resolved to the URL it would actually push to, so a repository that named its own remote cannot have the token sent to a host you did not list. Both settings unset means nothing is ever pushed. The token reaches git through a temporary askpass helper, never on a command line or in a remote URL, and it is masked in what the tool returns.

**Showing what a run did.** `get_diff` returns the unified diff of everything in the workspace repository that differs from HEAD, untracked files included as new-file diffs in the shape git writes, cut at 60k characters with a marker when it is longer. It goes empty once a run commits, so it is read before `git_commit`, not after.

**The workspace outlives the container.** `workspaces/conversations/<conversationId>` on the host is bind-mounted at `/workspace`. The directory is created before the container starts and reused by every run in that conversation, including across a harness restart. Everything outside `/workspace` dies with the container, which is stated in the tool description the model reads.

**Adoption, not duplication.** The container has a deterministic name, `theharness-<runId>`, and carries `app=theharness` and `run_id=<runId>` labels. When the harness comes back with no container id in the run record, it looks the name up and adopts the container that is already running instead of starting a second one. Two sandboxes for one run would mean two filesystems and one of them leaking.

**Reaping.** A sandbox is removed when its run reaches `COMPLETED` or `FAILED`, and a startup sweep removes every sandbox labelled `app=theharness` whose run is not live. Live means a run the store still has in progress with a heartbeat inside `RUN_STALE_TIMEOUT_MS`: with more than one replica that run is somebody else's, and its sandbox is not a leftover of this process. A run whose heartbeat has gone stale is marked `INTERRUPTED` by the same pass, so its sandbox is swept, and a resumed run adopts its sandbox by name when it is still there (the workspace is the same either way, so files outside `/workspace` survive adoption and not a replacement).

**What the sandbox is not.** It is not a security boundary against a malicious image or a kernel bug. There is no seccomp profile, no read-only root filesystem, and the Docker socket is deliberately not mounted anywhere inside it. Treat it as a place to run code you asked for, not as a jail for code you did not.


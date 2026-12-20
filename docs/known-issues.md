# Known issues

Every limitation the code has today. The three that decide whether you can run it as it stands are
also in the README.

1. **`mvn test` does not start a container.** The command lines are asserted, not executed, so the default suite cannot catch a broken `sandbox/Dockerfile`. `DockerSandboxIT` does build the image and run a command in it, but it is a `*IT` class that surefire never picks up: it runs only under `mvn -Pdocker-it verify`, on a machine with Docker.
2. **No seccomp or AppArmor profile**, and no read-only root filesystem. The sandbox limits make an accident cheap; they do not contain a determined exploit.
3. **Workspaces are pruned at startup and then once an hour.** `workspaces/conversations/<conversationId>` stays after a run ends, on purpose (that is what makes the next turn and a resume work), and a prune deletes the directories whose newest file is older than `WORKSPACE_RETENTION_DAYS`, skipping any id an in-progress run still holds. The repeat interval is one hour in `App` (`WORKSPACE_PRUNE_INTERVAL`), not a setting, so a directory can outlive the retention window by up to an hour.
4. **60 seconds per command by default.** A slow build or a test suite longer than `SANDBOX_COMMAND_TIMEOUT_SECONDS` is killed and reported as a timeout. What the command prints does reach a watching client while it runs: `run_command` output is batched into `stdout` trace events, flushed every 250 ms or 1 KB, which arrive inside the run's `update` frames. The model still gets one result at the end, cut at 16 KB.
5. **12 tool steps per run by default** (`MAX_TOOL_STEPS`). A run that needs more fails with `Exceeded max tool call steps (N)`.
6. **History is text only, and compaction is a digest.** A new turn sees earlier messages and answers, not the tool results behind them, so a turn that has to know what a command printed has to run it again. Past the budget the older turns are cut to one line each rather than summarised by the model.
7. **A conversation's turn list is appended one write at a time.** The append holds a per-conversation lock for its read-modify-write: a re-entrant lock for this process plus an OS file lock on `conversations/<id>.lock`, so a second harness process over the same directory waits instead of overwriting. The lock is per conversation, so appends to different conversations do not wait for each other. The run-to-conversation index is a map inside each process, refilled from the directory when its modified time changes.
8. **Run ids come from the client on `/resume`** and are validated only as path-safe characters; ownership is checked against the token's user id, but there is no rate limit.
9. **One run per run id at a time**, enforced by an in-JVM lock plus an OS file lock. A second request gets `409` rather than queueing.
10. **The console keeps its access token in memory.** The refresh token is in an HttpOnly cookie, and the console calls `POST /auth/refresh` when it loads and once more when a request comes back `401`. A reload costs a refresh round trip rather than a sign-in, and when that refresh is refused you sign in again.
11. **The sandbox runs as uid 1000** (`SANDBOX_UID`). If your host user is not that uid, files written into the mounted workspace may need a `chown` before you can edit them outside the container.


# Configuration

Read from the environment first, then from a `.env` at the repo root. [`.env.example`](../.env.example)
lists every variable with its default.

Read from the environment first, then from a `.env` at the repo root.

| Variable | Default | What it does |
| :--- | :--- | :--- |
| `OPENAI_API_KEY` | none, required | Model calls |
| `JWT_SECRET` | none, required | HS512 signing key, at least 32 bytes, shared with the authentication service |
| `AUTH_SERVICE_URL` | `http://localhost:8081` | Where `GET /validate` lives |
| `GIT_PUSH_TOKEN` | none | The token `git_push` authenticates with. Unset means every push is refused |
| `GIT_PUSH_ALLOWED_REMOTES` | none | Where `git_push` may push, comma separated. An entry is `host` (any repository on that host), `host/owner` (any repository of that owner), `host/owner/repo` (that repository), `*.host` for subdomains, for example `github.com/codesbysaravana/theharness`, or a literal prefix such as a `file:` URL for a remote that is not on the network. **Unset refuses every push**, even with `GIT_PUSH_TOKEN` set: a token with no allowlist is one `git remote add` away from a run handing it to whatever host a cloned repository names |
| `SANDBOX_IMAGE` | `theharness-sandbox:latest` | Image for `run_command` |
| `STUB_MODEL_TOOL_COMMAND` | unset | With `MODEL_PROVIDER=stub`, a command the stub asks `run_command` to run on the first step of every run, so a stubbed run still exercises the sandbox. Unset means the stub never calls a tool |
| `SANDBOX_BACKEND` | `docker` | Where a command runs: `docker` (one container per run through `DOCKER_HOST`) or `kubernetes` (one pod per run, created and exec'd through `kubectl`) |
| `SANDBOX_NAMESPACE` | `theharness` | Namespace the sandbox pods are created in |
| `SANDBOX_PVC` | `harness-data` | Claim the run workspaces live on, mounted in the harness and in every sandbox pod |
| `SANDBOX_PVC_MOUNT` | `/data` | Where that claim is mounted in the harness pod, so a workspace path becomes a `subPath` |
| `SANDBOX_NODE_NAME` | unset | The node this harness pod is on, from the downward API. A sandbox pod is pinned to it, because a ReadWriteOnce claim is only mountable from one node |
| `SANDBOX_POD_READY_SECONDS` | `120` | How long a sandbox pod may take to become Ready before the tool call fails |
| `SANDBOX_SERVICE_ACCOUNT` | none | Service account a sandbox pod runs as. It never gets a token either way |
| `SANDBOX_IMAGE_STORE` | `~/.cache/theharness/images` | Where `sandbox/build.sh --save` writes the image tarball, and where startup loads it from when the image is missing |
| `SANDBOX_BUILD_DIR` | `sandbox` | The directory holding the Dockerfile, used only when the image is missing and no tarball exists |
| `SANDBOX_IMAGE_ENSURE` | `true` | `false` skips the image check at startup |
| `SANDBOX_NETWORK` | `none` | `none` or `bridge`; anything else is passed to Docker as a network name |
| `SANDBOX_UID` | `1000` | The uid the sandbox runs as. A repository cloned on the host is handed to this uid so git inside the container accepts it |
| `FETCH_ALLOWED_HOSTS` | the public GitHub hosts | Comma-separated hosts `fetch_url` and `git_clone` may read from; `*.example.com` matches subdomains |
| `CLONE_CACHE_DIR` | `~/.cache/theharness/repos` | One bare mirror per repository `git_clone` has fetched |
| `CLONE_CACHE_TTL_SECONDS` | `300` | How long a mirror serves clones before it asks the remote again |
| `CLONE_CACHE_ENABLED` | `true` | `false` clones every repository straight from the remote |
| `CLONE_CACHE_MAX_BYTES` | `2147483648` | Disk the mirrors may take before the least recently used one is dropped, files and all |
| `SANDBOX_MEMORY` | `1g` | `--memory` and `--memory-swap` |
| `SANDBOX_CPUS` | `1.0` | `--cpus` |
| `SANDBOX_PIDS_LIMIT` | `256` | `--pids-limit` |
| `SANDBOX_WORKSPACE_DIR` | `workspaces` | Host directory that holds one workspace per conversation, under `conversations/` |
| `SANDBOX_COMMAND_TIMEOUT_SECONDS` | `60` | How long one `run_command` may run before it is killed |
| `SANDBOX_IDLE_TTL_SECONDS` | `45` | How long a container sits unused before it is evicted |
| `MAX_SANDBOX_CONTAINERS` | `8` | Most sandbox containers alive at once. A run counts from its first `run_command` until it ends or idles out. When the limit is reached the next `run_command` waits for a slot and the wait shows on the run as `sandbox_wait_ms`. 8 matched an uncapped run's throughput on a 2 vCPU box; it does not cover eight containers all hitting `SANDBOX_MEMORY` at once, see the comment on `Config.getMaxSandboxContainers` |
| `SANDBOX_WAIT_SECONDS` | `60` | How long a `run_command` waits for a container slot before it fails with `no sandbox slot free` |
| `SANDBOX_SECCOMP_PROFILE` | `sandbox/seccomp.json` | The seccomp profile every sandbox container is created with. The default is the one shipped beside the sandbox Dockerfile, and the harness will not start if the path does not exist: a sandbox that loses its profile silently looks hardened and is not. `unconfined` turns it off. With the dind sidecar, point this at a path on a volume both containers mount and the harness copies the shipped profile there at startup |
| `SANDBOX_APPARMOR_PROFILE` | empty | The AppArmor profile sandbox containers are created with. Empty keeps whatever the runtime applies by default (`docker-default`), which is still a profile; a name here needs that profile loaded on every host, and `unconfined` asks for none. The Kubernetes backend writes it as the pod annotation, with a bare name becoming `localhost/<name>` |
| `SANDBOX_READ_ONLY_ROOT` | `true` | `--read-only` for the container root, with tmpfs on `/tmp`, `/run`, `/var/tmp` and `/home/agent`, and the workspace bind mount as the only other writable place. `false` is the escape hatch for a host whose tools insist on writing elsewhere |
| `CONVERSATIONS_DIR` | `conversations` | Where conversation records are written |
| `CONVERSATION_HISTORY_TOKEN_BUDGET` | `6000` | How much earlier conversation a new turn carries before the older turns are cut down to a digest |
| `MAX_CONCURRENT_RUNS` | `32` | Max concurrent active runs, across everyone |
| `MAX_QUEUED_RUNS` | `64` | Runs allowed to wait for a slot once `MAX_CONCURRENT_RUNS` are active, served in arrival order. Past this the request gets a `429` with `Retry-After`. `0` turns the queue off |
| `RUN_QUEUE_WAIT_SECONDS` | `30` | The longest a queued run waits before it gets a `429` |
| `MAX_RUNS_PER_USER` | `4` | The most runs one user may have in flight at once, queued ones included. The next one is refused with a `429` and `Retry-After: 30`, rather than taking a place in the queue everyone shares. `0` turns the per-user cap off and leaves whoever arrives first free to hold every slot |
| `MAX_TOOL_STEPS` | `12` | Tool calls one run may make before it fails |
| `RUN_WALL_CLOCK_SECONDS` | `300` | Wall-clock limit for one run |
| `RUN_STALE_TIMEOUT_MS` | `60000` | A run with no heartbeat for this long is marked `INTERRUPTED` at startup |
| `RUN_RECLAIM_INTERVAL_MS` | `30000` | With the Postgres store, how often a process that stays up looks for a run whose heartbeat went stale and whose lease it can take, and marks it `INTERRUPTED`. This is what ends a run an instance died holding while the other replicas keep serving. `0` turns it off |
| `WORKSPACE_RETENTION_DAYS` | `7` | Conversation workspaces untouched for this long are pruned at startup and then once an hour |
| `METRICS_PORT` | `9091` | Where `GET /metrics` is served, on `METRICS_BIND` (`127.0.0.1` by default), separate from the API port |
| `STREAM_MODEL_OUTPUT` | `true` | Whether a model call streams its output while it runs, as `delta` events on the SSE stream. `false` gives one response per call. The stub provider never streams |
| `MODEL_NAME` | `gpt-4o-mini` | The model every run calls; anything the Responses API accepts works |
| `REASONING_EFFORT` | none | The reasoning effort a run asks for. Set it and the request also asks for a reasoning summary, because that summary is what streams while the model thinks |
| `MODEL_PROVIDER` | `openai` | `openai` or `stub`. `stub` answers every call from memory after a fixed wait, with fixed token counts, so a load test can measure the harness with the provider out of it. Refuses to start when `OPENAI_API_KEY` is set unless `STUB_MODEL_ALLOW_WITH_KEY=true` |
| `STUB_MODEL_ALLOW_WITH_KEY` | `false` | The second key to stub mode: `true` lets it run on a box that has a real key |
| `STUB_MODEL_DELAY_MS` | `250` | How long the stub waits before answering |
| `STUB_MODEL_INPUT_TOKENS` | `1024` | Input tokens the stub reports in `usage` |
| `STUB_MODEL_OUTPUT_TOKENS` | `64` | Output tokens the stub reports in `usage` |

Fixed in code today: port `8082`, 64 KB request bodies, 2 minutes to create a container, 16 KB of tool output per call before truncation. The model is not fixed: `MODEL_NAME` names it and defaults to `gpt-4o-mini`. The tool-step limit, the per-command timeout and the retention window are the environment variables above.


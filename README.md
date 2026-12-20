# theharness

A coding-agent harness in Java 21. One prompt goes in; a loop of OpenAI Responses API calls and sandboxed shell commands comes out, with every step checkpointed to disk so a run that dies resumes instead of starting over.


<p>
  <img alt="Java 21" src="https://img.shields.io/badge/Java-21-ED8B00?style=flat-square&logo=openjdk&logoColor=white">
  <img alt="Netty 4.2.21" src="https://img.shields.io/badge/Netty-4.2.21-00A98F?style=flat-square">
  <img alt="OpenAI Responses API" src="https://img.shields.io/badge/OpenAI-Responses%20API-412991?style=flat-square&logo=openai&logoColor=white">
  <img alt="Docker sandbox" src="https://img.shields.io/badge/sandbox-Docker-2496ED?style=flat-square&logo=docker&logoColor=white">
</p>

Most chat applications hide the loop: you send a prompt, text comes back, and you never see what the model tried. This is the other half, the part underneath. The harness takes a prompt, asks the model what to do, runs the tool it asks for inside a container, feeds the result back, and repeats until the model answers. Every step is written down as it happens, the run record to `runs/<runId>.json` and each trace event appended to `runs/<runId>.events.jsonl`, and the console streams those steps back while they are still running.

It is built on Netty, Jackson and `java.net.http`, with no framework in between. The agent loop runs on virtual threads so the event loop never blocks on model latency.

This README describes what the code does today, including what does not work yet. See Status and Known issues below.

## ⚠️ Status (read this first)

- **It has run on a real machine.** Last checked on `main` at `b0a5f12`, 20 December 2026: `mvn clean test` from a fresh clone passed on JDK 21 (Temurin 21.0.13.1) with Maven 3.9.9 on a box with no Docker: 288 tests, 0 failures, 8 skipped because the Postgres, Redis and S3 tests skip themselves when those services are absent. CI runs all 288 against live Postgres 16, Redis 7 and an S3 stand-in. The harness, the authentication service and the console have also run together on an Ubuntu 24.04 EC2 box in ap-south-1 (see BENCHMARKS.md).
- **The sandbox image builds and runs.** `docker build -t theharness-sandbox:latest sandbox/` was run on that box and `run_command` has executed real commands in a real container there. At startup the harness looks for the image once and builds it from `sandbox/` when neither the image nor a saved tarball is on the box.
- **One box runs the whole thing.** The harness on `8082`, the authentication service on `8081`, and the console served by nginx, which redirects `80` to `443` behind a self-signed certificate until there is a domain pointing at it. `deploy/nginx/` holds that config and `deploy/alert/` the health timer. `deploy/eks/README.md` treats this box as the deployment that keeps serving and the EKS cluster as the same build running beside it. CI runs four jobs on every push and pull request: `mvn test` with live Postgres, Redis and S3, the `docker-it` profile, the console's node tests, and the authentication module's gradle tests.
- **`mvn test` starts no container.** The Docker command lines are asserted against a fake executor there. One test does start a real container, `DockerSandboxIT`, which only runs under the `docker-it` profile (`mvn -Pdocker-it verify`), and CI runs that profile on every push and pull request. See Testing below.

## ✨ What it does

### The agent loop

`POST /chat` starts a run. `LLMService` asks the configured model provider for the next step with the registered tools attached; `ModelProviders` picks `OpenAiModelProvider` (`POST /v1/responses`) unless `MODEL_PROVIDER=stub`. If the model returns `function_call`s, the harness runs each one, sends the outputs back as `function_call_output` alongside `previous_response_id`, and asks again. It stops when the model returns text instead of a tool call, or after `MAX_TOOL_STEPS` tool calls (12 by default), whichever comes first.

Every transition is saved before the next network call: step count, `previous_response_id`, the pending tool calls and their statuses go into `runs/<runId>.json`, and every trace event the console renders is appended to `runs/<runId>.events.jsonl`. Reading a run back merges the two, so those two files are the run.

`POST /resume` picks a run up from that file. A tool call that was left `RUNNING` because the process died mid-command is not re-run silently: `resume` returns `409` and only re-executes it when the caller passes `retry_running: true`, because some commands are safe to run twice and some of them are `rm -rf`.

### Conversations and turns

A run is one execution. A conversation is what a person comes back to, and it is what owns the workspace.

- A **conversation** has an id, an owner, a title (the first line of the message that started it), timestamps, and its turns in order. It is one JSON file under `conversations/`, replaced atomically on every write.
- A **turn** is one user message and the run that executed it: the message, the run id, the assistant's answer, and a status. Turns are stored inside their conversation, so appending one is a single write.
- A **run** carries `conversationId` and `turnId`. The trace, the tool calls and the checkpoints stay on the run.

The first model call of a turn carries the conversation so far: earlier user messages and earlier assistant answers, as text. Tool calls and their output are never replayed into a later turn, because a result from a run that already finished is not something the next turn can act on, and it would grow every turn's context for nothing.

Past `CONVERSATION_HISTORY_TOKEN_BUDGET` (6000 tokens, estimated at four characters to a token) the last two turns stay verbatim and the turns before them are cut down to one line each in a single digest, which says how many turns it dropped. The digest is built in `ConversationCompactor` rather than by another model call: a model-written summary would add a request and a failure mode to the path that runs before a turn's first token.

A run made before conversations existed is migrated at startup: it gets a conversation with one turn, and its `workspaces/<runId>` directory moves under that conversation. Running the migration again is a no-op.

### The sandbox

The image is `theharness-sandbox:latest` (`SANDBOX_IMAGE`). `sandbox/build.sh` builds it ahead of time and tags it by the content of `sandbox/`, so an unchanged Dockerfile is a no-op and a changed one is a new tag; `--save` also writes the tarball the harness loads. At startup the harness looks for the image once: if it is missing it loads `$SANDBOX_IMAGE_STORE/<image>.tar`, and only when there is no tarball does it build from `sandbox/`. What each path costs is in BENCHMARKS.md, step 9.

`git_clone` keeps one bare mirror per repository under `CLONE_CACHE_DIR` and clones into the workspace from that mirror, so a second run that reads the same repository does not fetch it again. The mirror is refreshed when it is older than `CLONE_CACHE_TTL_SECONDS`, so a clone can lag the remote by up to that long; a mirror that cannot be made or refreshed falls back to a direct clone, which is what happened before the cache existed.

`run_command` gives the model one shell inside one container per run. The container is disposable; the workspace is not. One host directory per conversation is bind-mounted at `/workspace`, so files the agent writes outlive the container, and the next turn of the conversation comes back to the same files instead of an empty disk. Each command runs as `setsid -w sh -c ...`, in a process group of its own, so a timeout or a cancel stops the command and everything it started, and the tool reports the command's own exit code with what it printed. See The sandbox below for the limits and the lifecycle.

### Startup

Startup is the gap between the run being admitted and its sandbox being ready for the first command.

- **Admitted** is the moment `POST /chat` takes a permit and writes the run record, before any model call. That is `admittedAt` on the run.
- **Sandbox ready** is the moment a container for that run is confirmed running and about to take its first `docker exec`. That is `sandboxReadyAt`.

A container is made on the first `run_command`, not at admission, so a run that never calls a tool has no startup figure at all, and what it does have is model latency rather than environment setup. Admission is stamped once, when the run first starts; a resumed run keeps the original admission.

`GET /runs/{id}` reports the timestamps and the gaps between them: `admitted_at`, `first_model_call_at`, `first_tool_call_at`, `sandbox_ready_at`, `startup_ms`, `time_to_first_model_call_ms`, `time_to_first_tool_call_ms`, `total_ms`. Every trace event also carries `ts`, epoch millis from the harness clock, so a run's timeline can be read off its own record without a log line.

`queue_wait_ms` appears on a run that had to wait in the run queue for a slot (see `MAX_QUEUED_RUNS`). It is not part of `startup_ms`: that clock starts when the run is admitted, which is when it gets its slot.

`sandbox_wait_ms` appears on a run that had to wait for a container slot (see `MAX_SANDBOX_CONTAINERS`), summed over its tool calls. A run that never waited does not carry it. A run that waited has a `startup_ms` that includes the wait.

Keep the two numbers apart: `startup_ms` is the environment, and `time_to_first_model_call_ms` is the model. Quoting one as the other is how a startup claim stops being true.

### Streaming

`GET /runs/{id}/events` is a server-sent event stream: one `snapshot` when the client connects, an `update` on every checkpoint, and `done` when the run reaches a terminal state. While a model call is running with output streaming on (the default; `STREAM_MODEL_OUTPUT=false` turns it off, and the stub provider never streams), the stream also carries `delta` events, `{"kind":"text"|"reasoning","text":"..."}`, one per piece of model output as it arrives. A client that connects in the middle of a call is first sent what that call has produced so far, one `delta` per kind. Deltas are not stored: when the call finishes the output is in the run record and the next `update`, and the live text is dropped. A client that only wants checkpoints can ignore `delta`. Subscribers are held in-process by `RunEventBus`, so a harness restart drops open streams. The console does not reconnect when that happens: it falls back to one fetch of the run, and you reopen the stream by reloading the run view.

### Auth

Every route except `/health` needs a bearer token. `AuthVerifier` checks the HS512 signature locally with `JWT_SECRET`, then asks the authentication service (`GET /validate`) whether the session is still alive in Redis on every request, with no cache in front of it, so a logout or an account deleted through `DELETE /account` takes effect on the very next request. An account row deleted straight in the database instead ends its sessions within `AUTH_RECONCILE_SECONDS` (60 by default, `0` turns the sweep off), because nothing in Postgres can reach into Redis and the auth service sweeps for those accounts on that interval. The authentication service and the harness have to share the same `JWT_SECRET`.

### The console

React + Vite in `web/`. It talks to the real API through the dev-server proxy (`/api` to `:8082`, `/auth` to `:8081`), so the runs list, a single run, and its live trace are real data, not fixtures.

A tool call that changed files shows the change as a diff: `get_diff`'s own unified diff, and the `edit_file` and `write_file` arguments rebuilt as removed and added lines, per file, with a +/- count. `web/src/lib/diff.ts` reads the diff text and `web/src/lib/diffForEvent.ts` decides which tool calls have one; a call they cannot read keeps the plain key/value detail.

## 🏛️ Architecture

```mermaid
flowchart LR
    Client([Browser / curl]) --> Codec[HttpServerCodec]
    Codec --> Agg["HttpObjectAggregator (64 KB)"]
    Agg --> CORS[CorsHandler]
    CORS --> Disp[DispatcherHandler]
    Disp --> Router{"Router (METHOD:path)"}

    Router -->|GET /health| Health["200 OK"]
    Router -->|"everything else"| Auth["AuthFilter (Bearer JWT)"]
    Auth --> H[OpenaiHandler]
    Auth -->|401 / 503| Reject[Reject]

    H -->|virtual thread| LLM["LLMService (agent loop, MAX_TOOL_STEPS)"]
    LLM <-->|"POST /v1/responses"| OpenAI[("OpenAI")]
    LLM -->|"function_call"| Tools[ToolRegistry]
    Tools --> Time[get_current_time]
    Tools -->|"docker exec"| Sandbox[("Sandbox container<br/>/workspace = host dir")]
    LLM -->|"checkpoint"| Store[("runs/&lt;runId&gt;.json")]
    LLM -->|"publish"| Bus[RunEventBus] -->|SSE| H
```

### One run, end to end

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant N as Netty event loop
    participant V as Virtual thread (LLMService)
    participant O as OpenAI /v1/responses
    participant D as Docker

    C->>N: POST /chat {"prompt": "fix the failing test"}
    N->>V: startAsync(runId, prompt)
    V->>O: POST {model, input, tools}
    O-->>V: function_call run_command
    V->>D: docker run -d --name theharness-<runId> ... (once per run)
    V->>D: docker exec <cid> sh -c "..."
    D-->>V: exit_code + output
    V->>V: checkpoint runs/<runId>.json
    V->>O: POST {previous_response_id, function_call_output}
    O-->>V: message
    V->>D: docker rm -f <cid>
    V-->>N: RunResult
    N-->>C: 200 {"run_id": "...", "response": "..."}
```

## 🌐 HTTP API

All routes except `/health` require `Authorization: Bearer <jwt>` and answer `401` without one, `503` when the authentication service cannot be reached.

`GET /metrics` is a separate listener on `METRICS_PORT` (9091, bound to `METRICS_BIND`, `127.0.0.1` by default): Prometheus text with JVM heap, GC and the harness's own meters. It has no auth, which is why it does not share the API port. What is on it, and the alert that watches `/health`, are in Metrics and alerts below.

| Method | Path | What it does |
| :--- | :--- | :--- |
| `GET` | `/health` | Liveness: `status`, plus `active_runs`, `max_concurrent_runs`, `queued_runs` (the queue depth right now), `max_queued_runs` and `max_runs_per_user` |
| `POST` | `/chat` | Start a run. `{"prompt": "..."}`, optional `"async": true` to return `202` with the run id immediately, optional `"conversation_id": "..."` to add the run to an existing conversation as a new turn |
| `POST` | `/resume` | Continue a run from its checkpoint. `{"run_id": "...", "retry_running": false, "async": false}` |
| `GET` | `/runs` | Every run the caller owns, newest first |
| `GET` | `/runs/{id}` | One run: status, steps, tool calls, trace events, and its timeline (`admitted_at`, `first_model_call_at`, `first_tool_call_at`, `sandbox_ready_at`, `startup_ms`, `total_ms`), see Startup below |
| `GET` | `/runs/{id}/events` | SSE stream: `snapshot`, `update`, `done`, and `delta` while a model call is streaming (see Streaming below) |

```bash
TOKEN="<jwt from the authentication service>"

curl -s http://localhost:8082/health

curl -s -X POST http://localhost:8082/chat \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"prompt": "What files are in the workspace?"}'

curl -s -N http://localhost:8082/runs/<run-id>/events \
  -H "Authorization: Bearer $TOKEN"
```

| Status | When |
| :--- | :--- |
| `400` | Malformed JSON, missing `prompt`, missing `run_id`, a run id or conversation id that is not path-safe |
| `401` | No token, expired token, bad signature, or a session revoked in Redis |
| `403` | The run belongs to a different user |
| `404` | The run or the conversation does not exist |
| `409` | `resume` hit a tool call left `RUNNING` and `retry_running` is false; or the run is already locked by another request |
| `429` | Either `MAX_CONCURRENT_RUNS` runs are active and the queue (`MAX_QUEUED_RUNS`) is full or the run waited `RUN_QUEUE_WAIT_SECONDS` without a slot, or this caller already has `MAX_RUNS_PER_USER` runs in flight; the response carries `Retry-After` |
| `500` | OpenAI error, `Exceeded max tool call steps (N)`, or an unhandled fault |
| `503` | The authentication service is unreachable |

## 📦 The sandbox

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

## 🧰 Stack

- **Server:** Java 21, Netty 4.2.21, Jackson 2.18.2, `java.net.http` for the model call, virtual threads for the agent loop, and Micrometer 1.14.2 with the Prometheus registry behind `/metrics`. Built with Maven 3.9; there is no framework between the socket and the handler.
- **Sandbox:** Docker, with the image built from `sandbox/Dockerfile`: Debian bookworm slim, uid 1000, `git`, `bash`, `curl`, `ripgrep`, `jq`, build-essential, Python 3.11, Node 18.
- **Authentication service:** Java 21, Netty 4.1.100, PostgreSQL on Neon through HikariCP, Redis on Upstash through Lettuce, JJWT 0.12.3 (HS512), Argon2id (`argon2-jvm` 2.11), Gson, built with Gradle.
- **Console:** React 19, Vite 8, TypeScript, react-router 7, `motion`, GSAP and lenis for the landing page, with `node --test` for its own tests.
- **Tests and CI:** JUnit 5 (5.11.0), surefire 3.3.0, failsafe 3.5.2 for the one container test, GitHub Actions on Ubuntu with Temurin JDK 21 and Node 22.

## 🚀 Run it

Prerequisites: JDK 21, Maven 3.9, Docker, an OpenAI API key.

```bash
git clone https://github.com/codesbysaravana/theharness.git
cd theharness

docker build -t theharness-sandbox:latest sandbox/

# OPENAI_API_KEY and JWT_SECRET in the environment, or a .env at the repo root
mvn test
mvn compile exec:java -Dexec.mainClass="com.agent.app.App"
```

`JWT_SECRET` must be at least 32 bytes and must match the authentication service's secret. Without the authentication service running on `AUTH_SERVICE_URL` (default `http://localhost:8081`), every route except `/health` answers `503`.

The authentication service is its own Gradle build and binds `8081`:

```bash
cd authentication && gradle run
```

The console is its own npm build and proxies `/api` to `:8082` and `/auth` to `:8081`:

```bash
cd web && npm install && npm run dev     # http://localhost:5173
```

### Two caps, and why

`MAX_CONCURRENT_RUNS` protects the box: every run holds a CPU-bound sandbox and a model call, and the
semaphore is what keeps the machine from being asked for more than it has. It says nothing about
fairness. The first caller to arrive can take all 32 slots and everyone else waits behind them, so a
second cap sits next to it: `MAX_RUNS_PER_USER` runs in flight per user, queued ones included. Past it
the request gets a `429` with `Retry-After: 30`, which is long enough for a run to finish, instead of a
place in a queue that only moves when that user's own runs end. The count lives in the process, so a
restart starts at zero and a run a dead process left behind holds nothing; the slot goes back when the
run stops, which is the same moment it gives its global slot back.

### Measured on one EC2 box, 16 December 2026

The one-box path, measured before the Kubernetes work. Conditions: one `t3.xlarge` (4 vCPU / 16 GiB) in
`ap-south-1` running the harness, the authentication service and nginx; the load generator on a separate
`t3.medium`; commit `6ea18b3` plus the workspace fix; `MAX_CONCURRENT_RUNS=4`; sandbox 1 GB / 1 CPU; every
run a one-command prompt (`ls -la /workspace`) against a real `gpt-4o-mini` call.

| what | number | conditions |
|---|---|---|
| Concurrency ramp, 3 rounds a stage | POST ~450 ms, run 5.0-5.1 s at 1, 2, 4, 8 and 16 concurrent | cap 4, nothing failed |
| Requests rejected by the cap | 0 up to 4 concurrent; 12 at 8; 36 at 16 | a rejection costs the same ~450 ms as an accept |
| p95 of the accepted runs at 16 concurrent | 10.7 s, median flat | cap 4 |
| 20-minute soak | 194 completed, 0 failed, 212 rejected | cap 4, closed loop |
| Run latency in the soak | p50 2.8 s, p95 6.5 s, p99 10.4 s | same |
| Time to the first step | 1.85 s | same |
| Host CPU / memory in the soak | 10-30% / 1.4 of 15.4 GiB | same |
| Sandbox container peak | 129 MB of its 1 GB limit | same |
| JVM in use / max GC pause | ~19 MiB of a 2 GiB heap / 12 ms | after the metrics PR |

The run counts and latencies above are the load generator's own records, not the service's: the harness
did not export run counters at the time, so the run and load panels in Grafana were showing the load
generator's numbers.

## ☸️ Kubernetes

`deploy/` carries a second way to run the same services, on EKS, next to the one-box setup above. `deploy/eks/README.md` is the operator's document for it: the cluster, the box it was built beside, and the day-to-day commands.

- `deploy/eks/cluster.yaml` is the eksctl cluster spec: cluster `theharness` in `ap-south-1`, a VPC with no NAT gateway and nodes in public subnets, one managed node group of two `t3.large`, the EBS CSI driver, and a Pod Identity role that lets the collector write to X-Ray.
- `deploy/eks/storageclass.yaml` is the default encrypted `gp3` class.
- `deploy/helm/theharness` is the chart for the services: the harness (`harness.replicas`, default 1), two auth pods, an optional console, a ServiceMonitor that scrapes `/metrics` every 15s, and the Grafana dashboard. Which sandbox backend it installs is `sandbox.backend`:
  - `docker` (default): one harness pod with a privileged `dind` sidecar, in which the sandboxes run. The harness reaches that daemon through a Unix socket inside the pod, and the sandbox bind mounts name paths in the sidecar's view of the volume. This is the box shape.
  - `kubernetes`: one pod per run, created and exec'd through the API. No daemon, no privileged container, no socket; the cluster schedules the sandbox. The chart then also installs a ServiceAccount with a Role scoped to the namespace (pods, pods/exec, pods/log, pods/status), a default-deny NetworkPolicy for sandbox pods, and the claim they mount at `/workspace`. `SANDBOX_PVC_MOUNT` is where the harness has the same claim, so a workspace path here is a `subPath` there. A sandbox pod is pinned to the harness pod's node, because a ReadWriteOnce claim is only mountable from one node; across nodes, use a ReadWriteMany claim or one claim per pod with the S3 snapshots as the shared truth, since a replica hydrates a workspace at the start of a turn.
- `deploy/kind/` is the free path: one kind cluster on one machine, two harness replicas, Postgres and Redis in the cluster, and the console on a NodePort. `deploy/kind/up.sh` builds the images, loads them into the node and installs the chart; `deploy/kind/README.md` lists what to check, including the checks that only pass if the distributed code is right (a run started on one replica and streamed from the other, a cap that is global rather than per pod, a run that resumes on the other replica).
- `deploy/helm/observability/*.yaml` are values files for kube-prometheus-stack, Tempo and the OpenTelemetry collector.
- `deploy/eks/trace-probe.yaml` is a Job that calls `GET /runs` three times with a token signed for a session that does not exist, so the harness asks auth to validate it and auth answers `401`: three traces that span both services.

### Measured on EKS

The Kubernetes path was run on a live EKS cluster in `ap-south-1` on the night of 2026-12-19/20, at commit
`aebbe7b` for the checks and `2b4f893` for the console check. Every line below is a command that was run and
what it printed; [`docs/eks-measured-2026-12-20.md`](docs/eks-measured-2026-12-20.md) carries the command and
the output behind each one.

The conditions, once: EKS `theharness`, Kubernetes v1.37.3-eks-609cc31; two `t3.large` nodes (2 vCPU / 8 GiB
each), one in ap-south-1a and one in ap-south-1b; two harness replicas with required pod anti-affinity, one
per node; the workspace on an EFS `ReadWriteMany` claim mounted by both replicas and every sandbox pod;
Postgres 17 for the run store, conversations and leases, Redis 7 for the admission queue and the event
bridge; sandbox pods at 1 CPU / 1 GiB, with no service account token and all capabilities dropped. The load
ramp used the **stub** model provider, with no network and no tokens spent and one `run_command` per run, so
it measures the harness and the cluster rather than a model.

**The nine checks**

| what | result | conditions |
|---|---|---|
| Cluster, both nodes Ready, in different zones | 2 nodes, 1a and 1b | 2 x t3.large |
| Two harness replicas, one per node | 2/2 Running | required anti-affinity on `kubernetes.io/hostname` |
| A sandbox pod landing on the other node from the replica that admitted it | yes | scheduler's choice, no nodeSelector, no affinity |
| A file written by a sandbox on one node read by a sandbox on the other | yes | EFS ReadWriteMany |
| A run admitted on one replica streaming its trace to a client on the other | 9 events | Redis pub/sub bridge |
| The admission cap across the cluster, not per replica | 4 active, 2 queued, all 6 completed | `MAX_CONCURRENT_RUNS=4`, two replicas |
| A run whose replica is killed finishing on the other | COMPLETED, 62.3 s, side effect 1 line | no repeated side effect; a call killed mid-flight ends FAILED instead |
| The console served in the cluster and driven end to end in a browser | run completed 30.19 s, 6 events, 2,176 tokens, $0.000384 | commit `2b4f893`, `gpt-4o-mini`, the one check on a real model |
| Sandbox pod egress to the internet and to the metadata endpoint | closed | VPC CNI policy agent enabled |

**The load ramp**

The load client was the build box, 6 x `t3.xlarge` nodes (4 vCPU / 16 GiB each), with
`MAX_CONCURRENT_RUNS=200`, `MAX_SANDBOX_CONTAINERS=200`, sandbox memory 256 MiB, the stub provider with one
`run_command` per run, and a 90 s client timeout so a timeout means a run that did not finish rather than a
slow one. Each stage fires N concurrent `POST /chat` and waits
for all of them.

| concurrent | sent | HTTP 200 | rejected | p50 | p95 | p99 | max |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 32 | 32 | 32 | 0 | 10.87 s | 16.94 s | 18.06 s | 18.06 s |
| 64 | 64 | 64 | 0 | 15.78 s | 29.17 s | 30.68 s | 31.78 s |
| 100 | 100 | 100 | 0 | 23.54 s | 42.05 s | 43.64 s | 43.71 s |
| 200 | 200 | 200 | 0 | 45.51 s | 62.41 s | 63.14 s | 76.25 s |

**200 of 200 runs completed at the configured cap of 200, with nothing rejected**, because the admission
queue (400 deep) takes what the cap cannot start at once. Latency grows roughly linearly with concurrency,
and the run records say where it goes: at 200 concurrent the time from "this run needs a sandbox" to "the
sandbox pod is ready" (`startup_ms`) is **61-75 s**, against **1.6 s** at low concurrency, where the image is
already on the node and the pod is warm. At 200 concurrent the time to the first tool call is still **~600 ms**. The
queue is not the model, Postgres or the network: it is starting 200 sandbox pods (scheduling, image pull, the
EFS mount), and that is what binds on this deployment.

**There is no console in the chart.** The harness image is built from `pom.xml`, `src/` and `sandbox/` only (`.dockerignore` excludes everything else), so `web/` is not in it, and the chart has no nginx and no static files. What the EKS path serves is the API on `8082` and the metrics endpoint on `9091`, both reached with `kubectl port-forward`; nothing in it is exposed to the internet.

The images come from `deploy/eks/box-build.sh`, which exports the committed tree with `git archive` so no `.env` or untracked file reaches the image, and pushes `theharness/app` and `theharness/auth` to ECR tagged with the short commit. Both Dockerfiles are in that tree at the paths they build from (`Dockerfile`, `authentication/Dockerfile`), so nothing has to be renamed first; a directory given as its argument replaces the two root files. `deploy/eks/box-secret.sh` copies the box's `/srv/theharness/.env` into the `theharness-env` secret the chart reads.

The observability release reads an existing `grafana-admin` secret and never creates one, so Grafana will not start without it: `deploy/eks/grafana-secret.sh` makes that secret, with a random password, and the `observability` namespace it lives in. `deploy/eks/box-secret.sh` makes the `theharness` namespace the same way.

## 🔍 Test-case tracer

`tracer/` is a proof of concept and not part of the build: no Maven profile, CI job or test refers to it, it has no tests of its own, and its runner `tracer/run.ps1` is PowerShell, so CI on Ubuntu cannot run it. `tracer/README.md` describes it in full.

It takes test cases from `tracer/testcases/` (Gherkin `.feature` files, or a Jira/Xray/TestRail/Zephyr CSV export) and reports which classes and methods each step can reach, with call-site lines, plus what actually ran when the linked JUnit test executed. `StaticCallGraph.java` compiles `src/main/java` and `src/test/java` through the javac API and records the resolved calls; `RuntimeTracer.java` runs one JUnit test in a child JVM under the debugger to record what ran; `trace.py` maps each step to an entry point, walks the graph, compares the two and writes `tracer/build/report.html`. It needs JDK 21, Python 3 and Maven, and its runner is written for PowerShell (`tracer/run.ps1`, `mvn.cmd`), so the Linux CI job cannot run it as it stands.

## 📈 Metrics and alerts

Everything below is exported by the process on `http://127.0.0.1:9091/metrics`, in Prometheus text
format. Names are Micrometer's, which is to say Prometheus' conventions: dots become underscores,
counters get `_total`, and every duration is exported in **seconds** as `<name>_seconds` with a
`_count` and a `_sum`.

| Metric | Type | Labels | Answers |
| :--- | :--- | :--- | :--- |
| `harness_runs_started_total` | counter | none | How many runs were admitted |
| `harness_runs_duration_seconds` | histogram | `outcome` = `completed`, `failed`, `cancelled`, `interrupted` | How long a run held a slot; its `_count` is how many ended each way |
| `harness_runs_active` | gauge | none | Runs holding a slot right now |
| `harness_runs_queue_depth` | gauge | none | Runs waiting for a slot right now |
| `harness_runs_admission_wait_seconds` | histogram | none | How long a run waited for its slot before starting |
| `harness_sandbox_startup_seconds` | histogram | none | Time from "this run needs a container" to "the container is ready", creation or wake-up included |
| `http_server_requests_seconds` | histogram | `method`, `route`, `status` | Every HTTP request. `route` is the **template** (`/runs/{id}`, `unmatched`), never the path as asked, so a run id can never become a label |

A few queries, one per question the table above is meant to answer:

```promql
sum(increase(harness_runs_started_total[1h]))                                  # runs started
sum by (outcome) (increase(harness_runs_duration_seconds_count[1h]))           # completed / failed / cancelled
histogram_quantile(0.95, sum by (le) (rate(harness_runs_duration_seconds_bucket[5m])))   # p95 run time
harness_runs_active                                                            # in flight
harness_runs_queue_depth                                                       # queue depth
histogram_quantile(0.95, sum by (le) (rate(harness_runs_admission_wait_seconds_bucket[5m])))
histogram_quantile(0.95, sum by (le) (rate(harness_sandbox_startup_seconds_bucket[5m])))
sum by (route, status) (rate(http_server_requests_seconds_count[5m]))          # request rate by route
histogram_quantile(0.95, sum by (le, route) (rate(http_server_requests_seconds_bucket[5m])))
```

Durations are recorded with `publishPercentiles(0.5, 0.95, 0.99)` as well as histogram buckets, so
both `harness_runs_duration_seconds{quantile="0.95"}` and `histogram_quantile` work. The buckets are
Micrometer's defaults, which are tuned for sub-second work; a run takes seconds to minutes, so the
`histogram_quantile` line is coarse for run duration and the `quantile` series is the honest one
there. Scrape it every 15s or 30s:

```yaml
scrape_configs:
  - job_name: theharness
    static_configs:
      - targets: ["127.0.0.1:9091"]
```

The endpoint binds loopback by default, so a Prometheus on the box reaches it and nothing else does.
It is not behind the API's bearer token, which is exactly why it does not share the API port.

### The one alert that is wired up

Metrics nobody looks at are decoration, so one alert is real: `deploy/alert/` holds a health check and
a systemd timer that runs it every minute.

```bash
sudo deploy/alert/install.sh          # on the box, once
systemctl start theharness-alert.service
journalctl -t theharness-alert -n 5
```

What it does: `curl` the URL in `HARNESS_HEALTH_URL` (default `http://127.0.0.1:8082/health`), and when
the answer is not `200 {"status":"ok"...}` write one line to the journal, broadcast it with `wall` to
anyone logged in, and POST `{"text": "..."}` to `HARNESS_ALERT_WEBHOOK` if that is set. A still-failing
check repeats once an hour rather than every minute, and the recovery is reported once.

Every setting lives in `/etc/theharness-alert.env`, written with defaults by the installer; the script
reads it and never needs editing. To turn the alert into a push, set one value, `HARNESS_ALERT_WEBHOOK`
on **line 16 of `/etc/theharness-alert.env`**, to a URL that accepts `{"text": "..."}`: a Slack incoming
webhook, a Discord or Mattermost webhook. Telegram wants a chat id too, so it also uses
`HARNESS_ALERT_WEBHOOK_CHAT_ID` on line 17, with the URL `https://api.telegram.org/bot<token>/sendMessage`.
Unset means journal and `wall` only, which is the state the installer leaves it in. Then
`sudo systemctl restart theharness-alert.timer` so the next check rereads the file.

Why this and not something else: the box already has systemd, curl and journald, and none of them cost
anything. It catches the failure that matters most on a single box, which is the harness not answering
at all; a Grafana panel or a paid uptime service would catch the same thing for money and one more
service to keep alive. The cost is that the check is local: if the whole box is down, nothing on it can
say so, and that is what a second pair of eyes outside the box is for.

## ⚙️ Configuration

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
| `SANDBOX_MEMORY` | `1g` | `--memory` and `--memory-swap` |
| `SANDBOX_CPUS` | `1.0` | `--cpus` |
| `SANDBOX_PIDS_LIMIT` | `256` | `--pids-limit` |
| `SANDBOX_WORKSPACE_DIR` | `workspaces` | Host directory that holds one workspace per conversation, under `conversations/` |
| `SANDBOX_COMMAND_TIMEOUT_SECONDS` | `60` | How long one `run_command` may run before it is killed |
| `SANDBOX_IDLE_TTL_SECONDS` | `45` | How long a container sits unused before it is evicted |
| `MAX_SANDBOX_CONTAINERS` | `8` | Most sandbox containers alive at once. A run counts from its first `run_command` until it ends or idles out. When the limit is reached the next `run_command` waits for a slot and the wait shows on the run as `sandbox_wait_ms`. 8 matched an uncapped run's throughput on a 2 vCPU box; it does not cover eight containers all hitting `SANDBOX_MEMORY` at once, see the comment on `Config.getMaxSandboxContainers` |
| `SANDBOX_WAIT_SECONDS` | `60` | How long a `run_command` waits for a container slot before it fails with `no sandbox slot free` |
| `CONVERSATIONS_DIR` | `conversations` | Where conversation records are written |
| `CONVERSATION_HISTORY_TOKEN_BUDGET` | `6000` | How much earlier conversation a new turn carries before the older turns are cut down to a digest |
| `MAX_CONCURRENT_RUNS` | `32` | Max concurrent active runs, across everyone |
| `MAX_QUEUED_RUNS` | `64` | Runs allowed to wait for a slot once `MAX_CONCURRENT_RUNS` are active, served in arrival order. Past this the request gets a `429` with `Retry-After`. `0` turns the queue off |
| `RUN_QUEUE_WAIT_SECONDS` | `30` | The longest a queued run waits before it gets a `429` |
| `MAX_RUNS_PER_USER` | `4` | The most runs one user may have in flight at once, queued ones included. The next one is refused with a `429` and `Retry-After: 30`, rather than taking a place in the queue everyone shares. `0` turns the per-user cap off and leaves whoever arrives first free to hold every slot |
| `MAX_TOOL_STEPS` | `12` | Tool calls one run may make before it fails |
| `RUN_WALL_CLOCK_SECONDS` | `300` | Wall-clock limit for one run |
| `RUN_STALE_TIMEOUT_MS` | `60000` | A run with no heartbeat for this long is marked `INTERRUPTED` at startup |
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

## 🧪 Testing

`mvn test`, 288 tests, JUnit 5, no network and no Docker needed. Measured on a fresh clone of `b0a5f12` on
20 December 2026 with JDK 21 and Maven 3.9.9: 288 run, 0 failed, 8 skipped, the skips being the Postgres,
Redis and S3 tests, which skip when those services are absent and run in CI where they are up. Use
`mvn clean test` once a test file has changed: Maven recompiles only the sources whose timestamps moved, so
an incremental build can pass while a test file no longer compiles, and the first clean build is CI's.

| Suite | What it covers |
| :--- | :--- |
| `DockerCommandToolTest` | The exact `docker run` arguments (mount, limits, labels, network), adoption by recorded id and by name, waking a stopped container, recreating a missing one, refusing a run id that escapes the workspace root, reaping, the orphan sweep, output formatting and timeouts |
| `DockerSandboxExecutorTest` | Container lifecycle against a fake docker binary: creation, reuse, eviction, cancel mid-command, and the orphan sweep |
| `WorkspaceFileToolsTest` | `read_file`, `write_file` and `edit_file` inside the workspace, and their refusal to leave it |
| `WorkspaceScanToolsTest` | `list_files` and `search_text`: what they list and match, what they skip, literal versus regex, case sensitivity, the depth, entry and result caps and their markers, glob filters, and their refusal to leave the workspace |
| `WorkspaceGitToolsTest` | `git_commit` and `get_diff`: the author and committer they force, what a commit stages and leaves alone, its refusal when nothing is staged or the repository sits outside the workspace, the diff of tracked and untracked files together, its scoping and its cap, `git_commit` never pushing, and `git_push` refusing with no token and pushing a branch with one |
| `LLMServiceTest` | Virtual-thread dispatch, tool-call chaining through `previous_response_id`, the `RUNNING`-call guard, a real `FileRunStore` across a simulated restart, and the sandbox being reaped when a run completes |
| `LLMServiceConversationTest` | A second turn in a conversation running in the workspace the first turn built, the conversation id surviving a save, and starting in a conversation that does not exist writing no run |
| `LLMServiceHistoryTest` | What the first call of a turn carries: earlier turns as text, never a tool result, nothing from a turn that failed, and the digest once the budget is passed |
| `FileConversationStoreTest`, `ConversationServiceTest` | The conversation file round trip, ordering, overwrite in place, rejected ids, append order, finishing a turn twice, foreign and missing conversations, and concurrent appends from eight threads |
| `ConversationCompactorTest` | Under budget, over budget, the last two turns staying whole when they alone are too big, and the digest dropping its oldest lines first |
| `ConversationMigrationTest` | A pre-conversation run getting a conversation and its directory moved, a second pass changing nothing, an interrupted migration being reused rather than duplicated |
| `WorkspaceManagerTest` | Run and conversation directories, traversal and symlink rejection, and pruning that never deletes the directory holding the conversations |
| `RunEventBusTest` | Fan-out per run id, unsubscribe, a listener that throws |
| `OpenaiHandlerTest` | Request validation, error mapping, and the SSE stream end to end over an embedded channel |
| `AuthFilterTest`, `ConfigTest`, `AppTest` | JWT verification and rejection, `.env` parsing, the Netty scaffold |
| `StubModelProviderTest` | The stub answering with no HTTP call at all, its fixed wait and token count, and a reply shaped like the real Responses API |
| `NginxLimitsTest` | The per-IP limits in `deploy/nginx` staying above the harness's own cap, and sign-in keeping its tight bucket |
| `UserRunCapTest` | One user cannot take every slot: the cap refuses the run past it with the wait it should, another user is admitted while the first is full, and the slot comes back on completion, on failure, on cancellation and after a restart, with a cap of `0` meaning no limit |
| `HarnessMetricsTest` | The meters a scraper reads: a completed run counted once with its duration, a failed and a cancelled run counted under their outcome, the queue and in-flight gauges, and a request labelled by route template and status, never by run id |
| `ConversationLockTest` | Two services over one directory not losing each other's turns, an append waiting for a lock somebody else holds, and the lock map emptying once nobody holds one |
| `ConversationHandlerTest` | The conversation routes: create, list the caller's own newest first, get every turn in order with its run and answer, a running turn staying visible, another user's conversation refused, and the page size |
| `FileRunStoreListRecentTest` | A page of the newest runs parsing only the records it returns, counted rather than timed |
| `HostFetchToolsTest` | `fetch_url` and `git_clone`: the allowlist, a refused host never contacted, plain http, credentials and other ports refused, a redirect checked like the first request, the byte cap, and the clone running real git into the workspace |
| `RepoCacheTest` | One mirror per repository, a mirror past the TTL refreshed and a fresh one not, a failed refresh letting the caller clone directly, and no half-made mirror left behind |
| `SandboxImageTest` | The startup check: an image already there, a tarball loaded instead of built, a build when there is no tarball, a broken tarball falling through to a build, and the error when there is nothing to load and nothing to build |
| `RunRecordTest` | The copy the event bus hands out carries every field, and the copy written to disk keeps everything except the events |
| `InstructionsCoverEveryToolTest` | Every tool the registry is built with is named in the standing instructions the model is sent |
| `DockerSandboxIT` | The one test that starts a real container, under `mvn -Pdocker-it verify`: it builds `sandbox/`, runs a command as uid 1000, and checks that a command which prints after it sleeps keeps its output and its own exit code |

The console has its own tests, with no framework and no network: `cd web && npm test` runs `node --test test/*.test.ts` over the diff reader, the tool-call mapping and the rate table that prices a call.

What `mvn test` does not do: start a container. The git tools are the exception to the fakes: they run real `git` in a temp directory, and skip themselves when git is not on the PATH. Every Docker call is asserted against a fake executor, so a broken `sandbox/Dockerfile` or a Docker version that rejects a flag is what `DockerSandboxIT` is there to catch: it builds the image, runs a command in it, and reads the output and exit code back. It is a `*IT` class, so surefire never runs it, and it needs Docker on the machine.

CI runs four jobs on every push and every pull request (`.github/workflows/ci.yml`): `mvn -B -ntp test -Dtest.postgres=true -Dtest.redis=true -Dtest.s3=true` on Ubuntu with JDK 21 (Temurin) and the `~/.m2` cache, against throwaway Postgres 16, Redis 7 and an S3 stand-in, with a step that fails the job if a live test skipped instead of running; `mvn -B -ntp -Pdocker-it verify` with Docker available for `DockerSandboxIT`; `npm ci && npm test` in `web/` on Node 22; and `./gradlew test` in `authentication/` on JDK 21. The first job needs the three services and no Docker.

## ⚠️ Known issues

1. **`mvn test` does not start a container.** The command lines are asserted, not executed, so the default suite cannot catch a broken `sandbox/Dockerfile`. `DockerSandboxIT` does build the image and run a command in it, but it is a `*IT` class that surefire never picks up: it runs only under `mvn -Pdocker-it verify`, on a machine with Docker.
2. **No seccomp or AppArmor profile**, and no read-only root filesystem. The limits above make an accident cheap; they do not contain a determined exploit.
3. **Workspaces are pruned at startup and then once an hour.** `workspaces/conversations/<conversationId>` stays after a run ends, on purpose (that is what makes the next turn and a resume work), and a prune deletes the directories whose newest file is older than `WORKSPACE_RETENTION_DAYS`, skipping any id an in-progress run still holds. The repeat interval is one hour in `App` (`WORKSPACE_PRUNE_INTERVAL`), not a setting, so a directory can outlive the retention window by up to an hour.
4. **60 seconds per command by default.** A slow build or a test suite longer than `SANDBOX_COMMAND_TIMEOUT_SECONDS` is killed and reported as a timeout. What the command prints does reach a watching client while it runs: `run_command` output is batched into `stdout` trace events, flushed every 250 ms or 1 KB, which arrive inside the run's `update` frames. The model still gets one result at the end, cut at 16 KB.
5. **12 tool steps per run by default** (`MAX_TOOL_STEPS`). A run that needs more fails with `Exceeded max tool call steps (N)`.
6. **History is text only, and compaction is a digest.** A new turn sees earlier messages and answers, not the tool results behind them, so a turn that has to know what a command printed has to run it again. Past the budget the older turns are cut to one line each rather than summarised by the model.
7. **A conversation's turn list is appended one write at a time.** The append holds a per-conversation lock for its read-modify-write: a re-entrant lock for this process plus an OS file lock on `conversations/<id>.lock`, so a second harness process over the same directory waits instead of overwriting. The lock is per conversation, so appends to different conversations do not wait for each other. The run-to-conversation index is a map inside each process, refilled from the directory when its modified time changes.
8. **Run ids come from the client on `/resume`** and are validated only as path-safe characters; ownership is checked against the token's user id, but there is no rate limit.
9. **One run per run id at a time**, enforced by an in-JVM lock plus an OS file lock. A second request gets `409` rather than queueing.
10. **The console keeps its access token in memory.** The refresh token is in an HttpOnly cookie, and the console calls `POST /auth/refresh` when it loads and once more when a request comes back `401`. A reload costs a refresh round trip rather than a sign-in, and when that refresh is refused you sign in again.
11. **The sandbox runs as uid 1000** (`SANDBOX_UID`). If your host user is not that uid, files written into the mounted workspace may need a `chown` before you can edit them outside the container.

## 📁 Repository structure

```text
src/main/java/com/agent/app/
├── App.java                 Netty bootstrap, route table, startup sweep, hourly workspace prune
├── MetricsServer.java       the Prometheus endpoint on its own loopback listener
├── router/                  Router, DispatcherHandler, CORS, JsonResponses
├── handlers/                OpenaiHandler: /chat, /resume, /runs, cancel, SSE; ConversationHandler: /conversations
├── services/                LLMService (agent loop, checkpoints, terminal reaping), ModelProvider with its
│                            OpenAI and stub implementations, RunAdmission, TraceRecorder, BackoffSleeper
├── tools/                   Tool, ToolRegistry, SandboxExecutor and DockerSandboxExecutor, DockerCommandTool,
│                            SandboxSpec, SandboxImage, WorkspaceFileTools, WorkspaceScanTools, WorkspaceGitTools,
│                            HostFetchTools, RepoCache
├── runs/                    RunRecord, RunStore, FileRunStore, InMemoryRunStore, RunEventBus
├── conversations/           ConversationRecord, Turn, ConversationStore, FileConversationStore,
│                            InMemoryConversationStore, ConversationService (turn appends), ConversationCompactor,
│                            ConversationMigration
├── auth/                    AuthFilter, AuthVerifier (local HS512 + /validate)
├── metrics/                 HarnessMetrics (the meters), HttpMetricsHandler (one per request)
├── workspace/               WorkspaceManager (per-conversation directories, path guard, prune)
└── config/Config            env and .env loading

Dockerfile                   the harness service image for EKS (no web/ in it)
deploy/nginx/                one-box nginx: console, /api, /auth, per-IP limits
deploy/alert/                the health check, its systemd timer and its installer
deploy/eks/                  eksctl cluster spec, gp3 StorageClass, image and secret scripts, trace probe
deploy/helm/theharness/      chart: harness + dind sidecar + auth, ServiceMonitor, Grafana dashboard
deploy/helm/observability/   values for kube-prometheus-stack, Tempo and the OpenTelemetry collector
sandbox/Dockerfile           the sandbox image run_command uses
src/test/java/               the suite described above
authentication/              separate Gradle build: JWT, Argon2id, Redis sessions (port 8081), and its Dockerfile
web/                         React + Vite console (port 5173)
tracer/                      test-case call tracer (POC, PowerShell runner, not in the build)
runs/                        run snapshots, their event logs and lock files (gitignored)
conversations/               conversation records (gitignored)
workspaces/conversations/    one workspace directory per conversation (gitignored)
```

`BENCHMARKS.md` records container cold-start measurements taken on Docker Desktop for Windows.

---

*The harness is the engine under a coding agent: a prompt goes in, the model picks a tool, the tool runs in a container, the result goes back, and every step is on disk so a run that dies can be resumed.*

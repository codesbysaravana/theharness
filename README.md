# theharness

A coding-agent harness in Java 21. One prompt goes in; a loop of OpenAI Responses API calls and sandboxed shell commands comes out, with every step checkpointed to disk so a run that dies resumes instead of starting over.

<p>
  <a href="#what-it-does">What it does</a> &nbsp;|&nbsp;
  <a href="#the-sandbox">The sandbox</a> &nbsp;|&nbsp;
  <a href="#architecture">Architecture</a> &nbsp;|&nbsp;
  <a href="#run-it">Run it</a> &nbsp;|&nbsp;
  <a href="#configuration">Configuration</a> &nbsp;|&nbsp;
  <a href="#known-issues">Known issues</a>
</p>

<p>
  <img alt="Java 21" src="https://img.shields.io/badge/Java-21-ED8B00?style=flat-square&logo=openjdk&logoColor=white">
  <img alt="Netty 4.2.21" src="https://img.shields.io/badge/Netty-4.2.21-00A98F?style=flat-square">
  <img alt="OpenAI Responses API" src="https://img.shields.io/badge/OpenAI-Responses%20API-412991?style=flat-square&logo=openai&logoColor=white">
  <img alt="Docker sandbox" src="https://img.shields.io/badge/sandbox-Docker-2496ED?style=flat-square&logo=docker&logoColor=white">
</p>

Most chat applications hide the loop: you send a prompt, text comes back, and you never see what the model tried. This is the other half, the part underneath. The harness takes a prompt, asks the model what to do, runs the tool it asks for inside a container, feeds the result back, and repeats until the model answers. Every step is written to `runs/<runId>.json` as it happens, and the console streams those steps back while they are still running.

It is built on Netty, Jackson and `java.net.http`, with no framework in between. The agent loop runs on virtual threads so the event loop never blocks on model latency.

This README describes what the code does today, including what does not work yet. See [Status](#status) and [Known issues](#known-issues).

## Status

- **Runs locally. Nothing is deployed.** Last checked on `main`, 14 December 2026: `mvn test` runs 46 tests, all passing (JDK 21, Maven 3.9.9).
- **The sandbox image is not built by anything automatic.** `sandbox/Dockerfile` was written on a machine with no Docker daemon, so the first `docker build` on a real machine will also be its first real test. Until it is built, `run_command` fails with Docker's "Unable to find image" error.
- **No test starts a container.** The Docker command lines are asserted against a fake executor; nothing in this repo has run `docker run` in CI. See [Testing](#testing).

## What it does

### The agent loop

`POST /chat` starts a run. `LLMService` asks `/v1/responses` for the next step with the registered tools attached. If the model returns `function_call`s, the harness runs each one, sends the outputs back as `function_call_output` alongside `previous_response_id`, and asks again. It stops when the model returns text instead of a tool call, or after 5 tool steps, whichever comes first.

Every transition is saved before the next network call: step count, `previous_response_id`, the pending tool calls and their statuses, and the trace events the console renders. That file is the run.

`POST /resume` picks a run up from that file. A tool call that was left `RUNNING` because the process died mid-command is not re-run silently: `resume` returns `409` and only re-executes it when the caller passes `retry_running: true`, because some commands are safe to run twice and some of them are `rm -rf`.

### The sandbox

`run_command` gives the model one shell inside one container per run. The container is disposable; the workspace is not. A host directory per run id is bind-mounted at `/workspace`, so files the agent writes outlive the container, and a resumed run comes back to the same files instead of an empty disk. See [The sandbox](#the-sandbox) for the limits and the lifecycle.

### Streaming

`GET /runs/{id}/events` is a server-sent event stream: one `snapshot` when the client connects, an `update` on every checkpoint, and `done` when the run reaches a terminal state. Subscribers are held in-process by `RunEventBus`, so a harness restart drops open streams. The console does not reconnect when that happens: it falls back to one fetch of the run, and you reopen the stream by reloading the run view.

### Auth

Every route except `/health` needs a bearer token. `AuthVerifier` checks the HS512 signature locally with `JWT_SECRET`, then asks the authentication service (`GET /validate`) whether the session is still alive in Redis, so a logout takes effect within one cache window (30 seconds). The authentication service and the harness have to share the same `JWT_SECRET`.

### The console

React + Vite in `web/`. It talks to the real API through the dev-server proxy (`/api` to `:8082`, `/auth` to `:8081`), so the runs list, a single run, and its live trace are real data, not fixtures.

## Architecture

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

    H -->|virtual thread| LLM["LLMService (agent loop, 5 steps)"]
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

## HTTP API

All routes except `/health` require `Authorization: Bearer <jwt>` and answer `401` without one, `503` when the authentication service cannot be reached.

| Method | Path | What it does |
| :--- | :--- | :--- |
| `GET` | `/health` | Liveness. `{"status":"ok"}` |
| `POST` | `/chat` | Start a run. `{"prompt": "..."}`, optional `"async": true` to return `202` with the run id immediately |
| `POST` | `/resume` | Continue a run from its checkpoint. `{"run_id": "...", "retry_running": false, "async": false}` |
| `GET` | `/runs` | Every run the caller owns, newest first |
| `GET` | `/runs/{id}` | One run: status, steps, tool calls, trace events |
| `GET` | `/runs/{id}/events` | SSE stream: `snapshot`, `update`, `done` |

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
| `400` | Malformed JSON, missing `prompt`, missing `run_id`, or a run id with no snapshot |
| `401` | No token, expired token, bad signature, or a session revoked in Redis |
| `403` | The run belongs to a different user |
| `409` | `resume` hit a tool call left `RUNNING` and `retry_running` is false; or the run is already locked by another request |
| `500` | OpenAI error, `Exceeded max tool call steps (5)`, or an unhandled fault |
| `503` | The authentication service is unreachable |

## The sandbox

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

**The workspace outlives the container.** `workspaces/<runId>` on the host is bind-mounted at `/workspace`. The directory is created before the container starts and reused for the rest of the run, including across a harness restart. Everything outside `/workspace` dies with the container, which is stated in the tool description the model reads.

**Adoption, not duplication.** The container has a deterministic name, `theharness-<runId>`, and carries `app=theharness` and `run_id=<runId>` labels. When the harness comes back with no container id in the run record, it looks the name up and adopts the container that is already running instead of starting a second one. Two sandboxes for one run would mean two filesystems and one of them leaking.

**Reaping.** A container is removed when its run reaches `COMPLETED` or `FAILED`, and any container labelled `app=theharness` whose run is no longer in progress is swept at startup. A container whose run is still unfinished is left alone, because the resumed run is going to adopt it.

**What the sandbox is not.** It is not a security boundary against a malicious image or a kernel bug. There is no seccomp profile, no read-only root filesystem, and the Docker socket is deliberately not mounted anywhere inside it. Treat it as a place to run code you asked for, not as a jail for code you did not.

## Run it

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

## Configuration

Read from the environment first, then from a `.env` at the repo root.

| Variable | Default | What it does |
| :--- | :--- | :--- |
| `OPENAI_API_KEY` | none, required | Model calls |
| `JWT_SECRET` | none, required | HS512 signing key, at least 32 bytes, shared with the authentication service |
| `AUTH_SERVICE_URL` | `http://localhost:8081` | Where `GET /validate` lives |
| `SANDBOX_IMAGE` | `theharness-sandbox:latest` | Image for `run_command` |
| `SANDBOX_NETWORK` | `none` | `none` or `bridge`; anything else is passed to Docker as a network name |
| `SANDBOX_MEMORY` | `1g` | `--memory` and `--memory-swap` |
| `SANDBOX_CPUS` | `1.0` | `--cpus` |
| `SANDBOX_PIDS_LIMIT` | `256` | `--pids-limit` |
| `SANDBOX_WORKSPACE_DIR` | `workspaces` | Host directory that holds one workspace per run |
| `MAX_CONCURRENT_RUNS` | `4` | Max concurrent active runs (`429` with `Retry-After` when full) |

Fixed in code today: port `8082`, 64 KB request bodies, model `gpt-4o-mini`, 5 tool steps, 30 s per command, 2 min to create a container, 16 KB of tool output per call before truncation.

## Testing

`mvn test`, 51 tests, JUnit 5, no network and no Docker needed:

| Suite | What it covers |
| :--- | :--- |
| `DockerCommandToolTest` | The exact `docker run` arguments (mount, limits, labels, network), adoption by recorded id and by name, waking a stopped container, recreating a missing one, refusing a run id that escapes the workspace root, reaping, the orphan sweep, output formatting and timeouts |
| `LLMServiceTest` | Virtual-thread dispatch, tool-call chaining through `previous_response_id`, the `RUNNING`-call guard, a real `FileRunStore` across a simulated restart, and the sandbox being reaped when a run completes |
| `RunEventBusTest` | Fan-out per run id, unsubscribe, a listener that throws |
| `OpenaiHandlerTest` | Request validation, error mapping, and the SSE stream end to end over an embedded channel |
| `AuthFilterTest`, `ConfigTest`, `AppTest` | JWT verification and rejection, `.env` parsing, the Netty scaffold |

What the suite does not do: start a real container. Every Docker call is asserted against a fake executor, so a broken `sandbox/Dockerfile` or a Docker version that rejects a flag will only show up on a machine with Docker.

## Known issues

1. **Nothing has run against a real container in CI.** The command lines are asserted, not executed. The first real test is `docker build` plus one `POST /chat` on a machine with Docker.
2. **No seccomp or AppArmor profile**, and no read-only root filesystem. The limits above make an accident cheap; they do not contain a determined exploit.
3. **Workspace directories are never cleaned up.** `workspaces/<runId>` stays after the run ends, on purpose (that is what makes a resume work), but nothing prunes it, so the directory grows one folder per run.
4. **30 seconds per command.** A slow build or a test suite longer than that is killed and reported as a timeout. There is no streaming output for long commands.
5. **5 tool steps per run**, and the model is hardcoded to `gpt-4o-mini` in `LLMService`.
6. **The sandbox is the only tool that touches files.** There is no `read_file` or `edit_file` tool in this repo; the model reads and writes everything through `sh`.
7. **Run ids come from the client on `/resume`** and are validated only as path-safe characters; ownership is checked against the token's user id, but there is no rate limit.
8. **One run per run id at a time**, enforced by an in-JVM lock plus an OS file lock. A second request gets `409` rather than queueing.
9. **The console keeps its access token in memory.** A page reload signs you out; there is no refresh flow wired in the UI yet.
10. **No CI.** Tests run when someone runs them.
11. **The sandbox runs as uid 1000.** If your host user is not 1000, files written into the mounted workspace may need a `chown` before you can edit them outside the container.

## Layout

```text
src/main/java/com/agent/app/
├── App.java                 Netty bootstrap, route table, startup sandbox sweep
├── router/                  Router, DispatcherHandler, CORS
├── handlers/                OpenaiHandler: /chat, /resume, /runs, SSE
├── services/LLMService      the agent loop, checkpoints, terminal reaping
├── tools/                   Tool, ToolRegistry, DockerCommandTool, SandboxSpec
├── runs/                    RunRecord, RunStore, FileRunStore, RunEventBus
├── auth/                    AuthFilter, AuthVerifier (local HS512 + /validate)
└── config/Config            env and .env loading

sandbox/Dockerfile           the sandbox image run_command uses
src/test/java/               the suite described above
authentication/              separate Gradle build: JWT, Argon2id, Redis sessions (port 8081)
web/                         React + Vite console (port 5173)
runs/                        run snapshots and lock files (gitignored)
workspaces/                  one workspace directory per run (gitignored)
```

`BENCHMARKS.md` records container cold-start measurements taken on Docker Desktop for Windows.

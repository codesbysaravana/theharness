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

This README describes what the code does today, including what does not work yet. Every figure in it was
measured, and the conditions it was measured under travel with it.

![The console on one run: the prompt, the trace, and the file the run wrote](docs/screenshots/console-run-trace.png)

*The console on a real run: 8 events, 4,187 tokens, $0.000661, 7.54 s end to end, and the `write_file` call
rebuilt as a diff.*

## Numbers

Every figure here was measured on the build, and each one carries the conditions it was taken under.
[Measured](#measured) has the tables and the commands behind them.

| what | number | conditions |
|---|---|---|
| 400 concurrent runs, attempted | 374 completed, 0 rejected, 26 unfinished at the client's 4-minute window | EKS, 3 replicas, real `gpt-4o-mini`, cap 250, queue 400 |
| 300 concurrent runs | 300 of 300 completed, p50 24.7 s, p95 45.4 s | same run |
| Sandbox pod ready, p50 | 12.1 s at 100 concurrent, 27.7 s at 400, p95 56 s at 400 | against a 1.6 s warm floor |
| First model call on the wire, p50 | 26-174 ms | admitted to request sent, same runs |
| Provider throughput | 593.7 requests/min, 12% of the key's 5,000/min ceiling, 0 retries | 100 runs, 4 model calls and 3 tool calls each |
| Failover, the replica holding 41 leases force-deleted | 79 completed, 41 `INTERRUPTED`, nothing ran twice | recovery in 20-28 s: 20 s lease TTL plus one 5 s reclaim pass |
| One box, 20-minute soak | 194 completed, 0 failed, p50 2.8 s, p95 6.5 s, p99 10.4 s | `t3.xlarge`, cap 4, real `gpt-4o-mini` |
| Tests | 288, four CI jobs | `b0a5f12`, 20 December 2026 |

**What binds at scale is the sandbox, not the model.** The first model call is on the wire in 26-174 ms and
the provider sat at 12% of its request ceiling, while the cluster took 12 to 28 seconds to have a sandbox pod
ready for that run's first command. If the question is how many agents at once, the cluster is what has to
be fixed first: pod scheduling, the image pull on a node that has not run it, and the EFS mount.

## Quickstart

JDK 21, Maven 3.9, Docker, an OpenAI API key.

```bash
git clone https://github.com/codesbysaravana/theharness.git && cd theharness
docker build -t theharness-sandbox:latest sandbox/
export OPENAI_API_KEY=sk-... JWT_SECRET=$(openssl rand -hex 32)
mvn compile exec:java -Dexec.mainClass="com.agent.app.App"     # http://localhost:8082/health
```

`JWT_SECRET` must be at least 32 bytes and must match the authentication service's, which is its own
Gradle build on `:8081`. Without it running on `AUTH_SERVICE_URL`, every route except `/health` answers
`503`.

```bash
cd authentication && gradle run
```

The console is its own npm build and proxies `/api` to `:8082` and `/auth` to `:8081`:

```bash
cd web && npm install && npm run dev     # http://localhost:5173
```

A `.env` at the repo root works instead of exported variables. [`.env.example`](.env.example) lists every
setting with its default, and [docs/configuration.md](docs/configuration.md) says what each one does.

## What makes it different

- **No framework between the socket and the handler.** Java 21, Netty, Jackson, `java.net.http`; the agent loop runs on virtual threads, so the event loop never blocks on model latency.
- **Every transition is on disk before the next network call.** Step count, `previous_response_id` and each tool call's status go into `runs/<runId>.json`, and `POST /resume` picks a dead run up from there. A call left `RUNNING` is not re-run silently: `resume` answers `409` until the caller passes `retry_running: true`, because some commands are safe to run twice and some are `rm -rf`. [docs/architecture.md](docs/architecture.md)
- **The sandbox is a container with limits, and the network is off.** 1 GB, 1 CPU, 256 pids, all capabilities dropped, no-new-privileges, a read-only root, a pinned seccomp allowlist, `--network none` by default. Content gets in through host-side `fetch_url` and `git_clone` behind an allowlist, not through the sandbox. [docs/sandbox.md](docs/sandbox.md)
- **A conversation owns the workspace.** One host directory per conversation is bind-mounted at `/workspace` and reused by every turn, so the next turn comes back to the files instead of an empty disk.
- **Two caps, not one.** `MAX_CONCURRENT_RUNS` protects the box; `MAX_RUNS_PER_USER` stops the first caller from taking every slot. Past either one, `429` with `Retry-After`.
- **The trace streams while the run is going.** `GET /runs/{id}/events` sends `snapshot`, `update`, `delta` and `done`, so the console shows model output as it arrives.

## How it works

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

### The agent loop

`POST /chat` starts a run. `LLMService` asks the configured model provider for the next step with the registered tools attached; `ModelProviders` picks `OpenAiModelProvider` (`POST /v1/responses`) unless `MODEL_PROVIDER=stub`. If the model returns `function_call`s, the harness runs each one, sends the outputs back as `function_call_output` alongside `previous_response_id`, and asks again. It stops when the model returns text instead of a tool call, or after `MAX_TOOL_STEPS` tool calls (12 by default), whichever comes first.

Every transition is saved before the next network call: step count, `previous_response_id`, the pending tool calls and their statuses go into `runs/<runId>.json`, and every trace event the console renders is appended to `runs/<runId>.events.jsonl`. Reading a run back merges the two, so those two files are the run.

`POST /resume` picks a run up from that file. A tool call that was left `RUNNING` because the process died mid-command is not re-run silently: `resume` returns `409` and only re-executes it when the caller passes `retry_running: true`, because some commands are safe to run twice and some of them are `rm -rf`.

### The console

React + Vite in `web/`. It talks to the real API through the dev-server proxy (`/api` to `:8082`, `/auth` to `:8081`), so the runs list, a single run, and its live trace are real data, not fixtures.

![The run list](docs/screenshots/console-run-list.png)

*The run list: runs, clean rate, median run, tokens and steps for the last seven days, and every run's
status at a glance.*

A tool call that changed files shows the change as a diff: `get_diff`'s own unified diff, and the `edit_file` and `write_file` arguments rebuilt as removed and added lines, per file, with a +/- count. `web/src/lib/diff.ts` reads the diff text and `web/src/lib/diffForEvent.ts` decides which tool calls have one; a call they cannot read keeps the plain key/value detail.

### The sandbox

One container per run, started on the first `run_command`, removed when the run ends. The image is
`sandbox/Dockerfile`: Debian bookworm slim, uid 1000, git, bash, ripgrep, jq, build-essential, Python 3.11
and Node 18. Every run gets the same limits:

| Flag | Default | Why |
| :--- | :--- | :--- |
| `--memory` / `--memory-swap` | `1g` / `1g` | One runaway process cannot take the host's memory, and swap is pinned to the same number so it cannot spill instead |
| `--cpus` | `1.0` | A busy loop gets one core, not all of them |
| `--pids-limit` | `256` | Stops a fork bomb from exhausting the host's process table |
| `--cap-drop ALL` | - | No `NET_RAW`, no `SYS_ADMIN`, no ability to mount or change ownership |
| `--security-opt no-new-privileges` | - | `setuid` binaries inside the image cannot raise privilege |
| `--read-only` | on | The image is read-only at run time, so a command cannot leave anything behind outside the workspace. `SANDBOX_READ_ONLY_ROOT=false` turns it off |
| `--tmpfs` | `/tmp` 256m, `/run` 16m, `/var/tmp` 64m, `/home/agent` 256m | The writable paths a compiler, a package manager or git actually needs under a read-only root. They are memory, not disk, and they are gone with the container |
| `--security-opt seccomp=` | `sandbox/seccomp.json` | An allowlist pinned in the repo, not the runtime's default: a syscall it does not name fails with `EPERM` |
| `--security-opt apparmor=` | unset | `SANDBOX_APPARMOR_PROFILE` sets one where the host has a profile loaded; unset keeps `docker-default` |
| `--init` | - | Child processes get reaped; without it a long run fills the container with zombies |
| `--network` | `none` | See below |

The network is `none`, so nothing leaves and nothing is pulled in; `SANDBOX_NETWORK=bridge` turns it on and
the tool description changes with it, so the model knows which world it is in. Files survive the container
because `/workspace` is a host directory, and everything outside it dies with the container.
[docs/sandbox.md](docs/sandbox.md) has the rest: the allowlisted `fetch_url` and `git_clone`, the git tools,
adoption by name, and what the sandbox is not.

## Measured

![Grafana during the 400-run ramp](docs/screenshots/grafana-400-runs.png)

*The cluster under the ramp: 1,760 runs started in the hour, no harness pod restarts, run outcomes per
minute, and the p95 of run duration, admission wait and sandbox startup side by side, with the span rate
between the harness, Postgres and Redis underneath.*

### One box, 16 December 2026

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

### EKS, 20 December 2026: three replicas, real model calls, a failover drill

The Kubernetes path was run again at commit `a48528a` with **real gpt-4o-mini calls** instead of the stub,
three replicas instead of two, and a failover drill. Full numbers, commands and caveats:
[`docs/eks-distributed-2026-12-20.md`](docs/eks-distributed-2026-12-20.md).

Conditions: EKS `theharness` in `ap-south-1`, 9-10 x `t3.xlarge`, three harness replicas with required pod
anti-affinity, workspace on EFS `ReadWriteMany`, Postgres 17 on a gp3 volume, Redis 7, sandbox pods at
150m CPU / 192 MiB, `MAX_CONCURRENT_RUNS=250` and a 400-deep admission queue. Each run is one model call,
one `run_command` in a sandbox pod and one final model call; the client is a Job in the cluster hitting the
Service, so all three replicas share the work.

| concurrency | accepted | completed | p50 | p95 | p99 | sandbox ready p50 | first model call p50 |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 100 | 100 | 100 | 15.4s | 23.4s | 24.4s | 12.1s | 174ms |
| 200 | 200 | 200 | 23.2s | 34.9s | 38.4s | 19.6s | 26ms |
| 300 | 300 | 300 | 24.7s | 45.4s | 59.8s | 21.3s | 36ms |
| 400 | 400 | 374 | 31.3s | 59.2s | 64.5s | 27.7s | 29ms |

300 concurrent held with nothing rejected and nothing failed. At 400 nothing was rejected either, but 26
of 400 runs had not finished inside a four-minute client window. The cost at every stage is sandbox pod
startup, not the model: the first model call stays under 200 ms while sandbox readiness climbs from 12 s to
28 s (p95 56 s), against a 1.6 s warm floor.

**Failover drill.** 120 runs in flight across the three replicas (41/40/39), the replica holding 41 leases
force-deleted: 79 runs completed, **41 were marked `INTERRUPTED` with `Run interrupted after stale
heartbeat`** — the lease TTL (20 s) plus one reclaim pass (5 s), so recovery in about 20-28 s. Nothing ran
twice. A reclaimed run finishes on a surviving replica only through `POST /resume`, and a run interrupted
mid-tool-call refuses to resume without `retry_running=true` rather than repeating the side effect.

### EKS, 19-20 December 2026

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

The console in check 8 is the chart's optional `console` (`console.enabled`, off by default, image from
`web/Dockerfile`, nginx in front of it), turned on at NodePort 30080 for the run. The harness image
itself still ships no web assets. See [docs/kubernetes.md](docs/kubernetes.md#the-console-in-a-cluster).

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

### EKS with the model in the loop, 20 December 2026

The 200-concurrent ramp above ran the **stub** provider: no model call, one `run_command` per run, so it
measured the harness and the cluster and nothing upstream. This one puts the model back in the loop, and
every number below is read from the run records rather than from the load client's own timers.

Conditions: EKS `theharness`, Kubernetes v1.37.3-eks-609cc31, ap-south-1; 8 x `t3.xlarge` (4 vCPU / 16 GiB);
two harness replicas, one per node, required anti-affinity; workspace on an EFS `ReadWriteMany` claim;
Postgres 17 and Redis 7 in-cluster; sandbox one pod per run at 250m CPU / 256 MiB; `MAX_CONCURRENT_RUNS=100`,
queue 400, per-user cap off; `MODEL_PROVIDER=openai` with `gpt-4o-mini` and streaming on; commit `819dda3`.
Every run's prompt asks for three `run_command` steps, one command per response, so a run that follows it
is a four-call loop.

| what | number | conditions |
|---|---|---|
| Runs accepted / rejected / failed | 100 / 0 / 0 | all 100 completed; the whole burst took 40.4 s of wall clock |
| Model calls | 4 per run, 400 total, 3 tool calls per run | real Responses API calls, real sandbox pods; every run made exactly 4 |
| Run completion | p50 28.9 s, p95 34.8 s, p99 35.8 s | min 17.2 s, max 36.2 s |
| First model call dispatched | p50 134 ms, p95 187 ms, p99 223 ms | admitted -> request on the wire |
| First text token of the run | p50 27.4 s, p95 33.4 s | the first call answers with a tool call, so the first text lands on the last call; this is not provider latency on its own |
| First tool call dispatched | p50 3.3 s, p95 4.1 s | admitted -> the tool call starts, before the pod it needs is ready |
| Sandbox pod readiness | p50 20.3 s, p95 26.6 s, p99 26.8 s, min 6.5 s | against 1.6 s warm at low concurrency |
| Model requests per minute achieved | 593.7 | the key's own ceiling: 5000 requests/min, 2,000,000 tokens/min |
| Model retries (429, 500, 502, 503) | 0 | `harness_model_retries_total` had no samples after the burst |

**Sandbox startup is the binding constraint at this scale, not the provider.** The harness puts the first
model call on the wire in 134 ms, and the cluster needs about 20 s to have a sandbox pod ready for that
run's first command. Over the same burst the provider sat at 12% of its request ceiling and never asked for
a retry. If the number that matters is "how many agents at once", the cluster is what has to be fixed
first: pod scheduling, the sandbox image pull on a node that has not run it, and the EFS mount.

Reproduce it with `bench/loadtest.py burst --concurrency 100` and the shape in
[`deploy/eks/values-burst.yaml`](deploy/eks/values-burst.yaml).

## Observability

A run is one OpenTelemetry trace. The `run` span carries the run id, conversation id, model, tokens and
cost; `model.call`, `tool.call`, `sandbox.start`, `workspace.hydrate` and `workspace.checkpoint` hang under
it, so a run's time splits by kind of work instead of being one number. The instrumentation compiles
against the OpenTelemetry API only: with the java agent attached it exports over OTLP, and with no agent
every span is a no-op and the service behaves exactly as before.

On a single box, `deploy/box/observability/install.sh` installs Tempo, Prometheus and Grafana, all on
`127.0.0.1`, and publishes the dashboard at `/grafana/` behind nginx basic auth. The dashboard shows where
a run spends its time: model wait, tool execution and sandbox startup as bars, sandbox startup against the
1.6 s warm floor, and a table of run traces that opens a single run's timeline.

Measured on the box with one real run: 11.114 s total, 10.3 s of it in three model calls, 0.4 s in tools,
0.273 s of that in a cold container start, $0.000962. Details in [docs/observability.md](docs/observability.md).

## Kubernetes

`deploy/` runs the same services on EKS and on kind, through one chart: the harness, two auth pods, an
optional console, a ServiceMonitor and the Grafana dashboard, with the sandbox as either a `dind`
sidecar or one pod per run. `deploy/eks/README.md` is the operator's document, `deploy/kind/README.md`
is the free path on one machine, and [docs/kubernetes.md](docs/kubernetes.md) is the map of the
directory.

## Stack

- **Server:** Java 21, Netty 4.2.21, Jackson 2.18.2, `java.net.http` for the model call, virtual threads for the agent loop, and Micrometer 1.14.2 with the Prometheus registry behind `/metrics`. Built with Maven 3.9; there is no framework between the socket and the handler.
- **Sandbox:** Docker, with the image built from `sandbox/Dockerfile`: Debian bookworm slim, uid 1000, `git`, `bash`, `curl`, `ripgrep`, `jq`, build-essential, Python 3.11, Node 18.
- **Authentication service:** Java 21, Netty 4.1.100, PostgreSQL on Neon through HikariCP, Redis on Upstash through Lettuce, JJWT 0.12.3 (HS512), Argon2id (`argon2-jvm` 2.11), Gson, built with Gradle.
- **Console:** React 19, Vite 8, TypeScript, react-router 7, `motion`, GSAP and lenis for the landing page, with `node --test` for its own tests.
- **Tests and CI:** JUnit 5 (5.11.0), surefire 3.3.0, failsafe 3.5.2 for the one container test, GitHub Actions on Ubuntu with Temurin JDK 21 and Node 22.

## Status and limits

- **Proven.** 288 tests at `b0a5f12` on 20 December 2026: `mvn clean test` from a fresh clone, JDK 21
  (Temurin 21.0.13.1), Maven 3.9.9, on a box with no Docker. CI ran all 288 there against live Postgres 16,
  Redis 7 and an S3 stand-in, and the suite has grown since. The sandbox image builds and `run_command` has executed real commands in a
  real container, on one box and in a cluster.
- **Not covered by `mvn test`.** It starts no container: the Docker command lines are asserted against a
  fake executor. `DockerSandboxIT` builds the image and runs a command in it, under
  `mvn -Pdocker-it verify`, and CI runs that profile on every push.
- **The three limits that decide whether you can use it as it stands.** The sandbox is not a security
  boundary against a kernel bug, though the pinned seccomp allowlist, the read-only root, dropped
  capabilities and `no-new-privileges` close the obvious paths; 60 seconds per command; 12 tool steps per
  run. The other eight are in [docs/known-issues.md](docs/known-issues.md).
- **`tracer/` is a proof of concept.** No Maven profile, no CI job, no tests, and its runner is
  PowerShell, so the Linux CI cannot run it.

## Docs

- [BENCHMARKS.md](BENCHMARKS.md): the one-box load tests, the cold-start timings and the clone cache.
- [docs/eks-distributed-2026-12-20.md](docs/eks-distributed-2026-12-20.md): three replicas, real model calls, the failover drill, command by command.
- [docs/eks-measured-2026-12-20.md](docs/eks-measured-2026-12-20.md): the earlier EKS run with the stub provider.
- [docs/api.md](docs/api.md): every route, its request shape and its status codes.
- [docs/architecture.md](docs/architecture.md): conversations, streaming, auth and the startup clock.
- [docs/sandbox.md](docs/sandbox.md): the image, the limits, and every tool that touches the workspace.
- [docs/configuration.md](docs/configuration.md): every setting and what it does.
- [docs/operations.md](docs/operations.md): metrics, the alert that is wired up, and the startup numbers.
- [docs/testing.md](docs/testing.md): what each suite covers, and what it does not.
- [docs/known-issues.md](docs/known-issues.md): every limitation the code has today.
- [docs/kubernetes.md](docs/kubernetes.md), [deploy/eks/README.md](deploy/eks/README.md),
  [deploy/kind/README.md](deploy/kind/README.md): the cluster paths.
- [tracer/README.md](tracer/README.md): the test-case tracer.

## Development

`mvn test` is the whole default suite, no network and no Docker; the count moves with every commit, so the
only number quoted here is the one measured at a named commit above. Use `mvn clean test` once a test file
has changed, because Maven recompiles only the sources whose timestamps moved. `mvn -Pdocker-it
verify` adds `DockerSandboxIT`, the one test that builds the sandbox image and runs a command in a real
container. The console has its own tests: `cd web && npm test`.

CI runs four jobs on every push and pull request: `mvn test` against live Postgres, Redis and S3, the
`docker-it` profile, the console's node tests, and the auth module's gradle tests. Suite by suite, in
[docs/testing.md](docs/testing.md).

## Repository structure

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
deploy/helm/theharness/      chart: harness + dind sidecar + auth, optional console, ServiceMonitor, dashboard
deploy/helm/observability/   values for kube-prometheus-stack, Tempo and the OpenTelemetry collector
sandbox/Dockerfile           the sandbox image run_command uses
src/test/java/               the suite, in docs/testing.md
authentication/              separate Gradle build: JWT, Argon2id, Redis sessions (port 8081), and its Dockerfile
web/                         React + Vite console (port 5173)
tracer/                      test-case call tracer (POC, PowerShell runner, not in the build)
runs/                        run snapshots, their event logs and lock files (gitignored)
conversations/               conversation records (gitignored)
workspaces/conversations/    one workspace directory per conversation (gitignored)
docs/                        api, architecture, sandbox, configuration, operations, testing, known issues, kubernetes, EKS run
```

`BENCHMARKS.md` records the one-box load tests and the container cold-start measurements; `docs/eks-distributed-2026-12-20.md` records the three-replica EKS run with real model calls and the failover drill, and `docs/eks-measured-2026-12-20.md` the earlier stub-provider run.

## License

MIT, in [LICENSE](LICENSE). Contributions: [CONTRIBUTING.md](CONTRIBUTING.md). Security reports:
[SECURITY.md](SECURITY.md).

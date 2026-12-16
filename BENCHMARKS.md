# Benchmarks & Cold-Start Findings

## Step 1: Baseline Container Cold Start (`alpine:latest`)

- **Date:** 2026-12-13
- **Environment:** Windows (Git Bash UCRT64), Docker `27.5.1` (Docker Desktop WSL2 engine)
- **Image:** `alpine:latest` (`sha256:69447917796609cfd4bc55d0e4989e311549510ca3c5ee4eb768e25dce5f78bc`, pre-pulled before timing)
- **Command:**

```bash
for i in 1 2 3 4 5; do
    time docker run --rm alpine:latest true
done
```

### Raw Runs

| Run | Real | User | Sys |
| :--- | :--- | :--- | :--- |
| 1 | `6.008s` | `0.030s` | `0.045s` |
| 2 | `1.860s` | `0.105s` | `0.091s` |
| 3 | `1.627s` | `0.077s` | `0.091s` |
| 4 | `2.105s` | `0.123s` | `0.122s` |
| 5 | `1.912s` | `0.030s` | `0.137s` |

### Summary

- **Sorted (`real`):** `1.627s`, `1.860s`, **`1.912s`**, `2.105s`, `6.008s`
- **Median:** **`1.912s`**
- **Min / Max:** `1.627s` / `6.008s`
- **Takeaway:**
  - Run 1 (`6.008s`) hit initial Docker Desktop / WSL2 first-container warmup overhead, exceeding `5s` on the very first invocation.
  - Runs 2–5 settled into **`1.63s`–`2.11s`** (`1.912s` median), well under `5s` per sandbox boot.
  - Because creating a fresh container on *every* tool call still costs ~1.9s each time, keeping **one long-lived container per `runId`** (`docker run -d ... sleep infinity` + `docker exec` per `run_command`, which we'll hook up in Steps 2–3) avoids paying ~1.9s on every tool step.


## Step 5: Startup and concurrency curve on the EC2 box

- **Date:** 2026-12-16
- **Box:** AWS t3.large, 2 vCPU, 8 GiB, Ubuntu, JDK 21, Docker, ap-south-1. Commit `c99c936` (main after PRs 18, 21, 19, 20). The harness, auth service, nginx and the load script all ran on this one box, so the CPU figures include the load script.
- **Script:** `bench/loadtest.py`. Raw results are in `bench/results/`.

### Startup (admitted to sandbox ready, as the README defines it)

12 sequential runs, real model (`gpt-4o-mini`), each told to call `run_command`, `startup_ms` read from `GET /runs/{id}`. All 12 made a container.

| | Median | p95 (nearest rank of 12) | Worst | Best |
| :--- | ---: | ---: | ---: | ---: |
| `startup_ms` | 2277 ms | 30375 ms | 30375 ms | 2185 ms |
| `sandbox_only_ms` (container work, model wait taken out) | 258.5 ms | 301 ms | 301 ms | 244 ms |

All 12 `startup_ms` values: 2629, 2193, 2319, 30375, 2328, 2231, 2200, 2256, 2403, 2298, 2200, 2185.

- The median is under 5 s. The p95 and the worst case are not: one run took 30.4 s.
- `startup_ms` as defined runs from admission to sandbox ready, and the sandbox is made on the first `run_command`, so it contains the model's first answer. That one 30 s run waited about 30 s on the model before it asked for the tool; creating the container took 257 ms. So `startup_ms` is mostly model latency, and the container itself is the `sandbox_only_ms` row.
- Creating idle sandbox containers with the harness's flags, N at the same time (docker only, no harness): 8 at once median 837 ms, max 994 ms; 16 at once median 1550 ms, max 1936 ms; 32 at once median 3491 ms, max 4045 ms.

### Concurrency curve, stub model

`MODEL_PROVIDER=stub`: no provider calls and no containers (the stub answers with text, it never calls a tool). Closed loop, 30 s per level, one run per request. This measures the harness's own admission, run store and event path, not sandbox capacity.

Stub wait 250 ms:

| Concurrent runs | Completed in 30 s | Runs/min | p50 ms | p95 ms | Failures | Peak CPU % (whole box) | JVM RSS MB |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 4 | 439 | 871.0 | 271 | 298 | 0 | 40.4 | 152 |
| 8 | 900 | 1786.5 | 266 | 280 | 0 | 38.2 | 166 |
| 16 | 1817 | 3605.3 | 264 | 277 | 0 | 70.1 | 172 |
| 32 | 3627 | 7192.0 | 263 | 279 | 0 | 95.0 | 180 |

Stub wait 3000 ms:

| Concurrent runs | Completed in 30 s | Runs/min | p50 ms | p95 ms | Failures | Peak CPU % (whole box) | JVM RSS MB |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 4 | 40 | 78.9 | 3042 | 3048 | 0 | 25.0 | 132 |
| 8 | 80 | 157.3 | 3038 | 3083 | 0 | 22.2 | 145 |
| 16 | 160 | 314.0 | 3043 | 3094 | 0 | 24.5 | 153 |
| 32 | 320 | 626.8 | 3029 | 3117 | 0 | 29.6 | 158 |

- No failures and no 429 at any level up to the cap of 32. Throughput doubled each time the concurrency doubled.
- CPU was the first resource to climb: 95 % peak at 32 runs with a 250 ms stub, on 2 vCPUs shared with the load script. Memory never went below 6.7 GiB available.
- Levels above 32 were not run: the cap refuses them.
- Not measured: 32 runs that all hold a sandbox container, which is what a real tool-heavy load does. Each container is allowed 1 GiB and 1 CPU, so 32 of them can commit 32 GiB on an 8 GiB box.


## Step 6: Container cap, and the curve with real tool steps

- **Date:** 2026-12-16. Same t3.large (2 vCPU, 7.8 GiB) as step 5, real model (`gpt-4o-mini`), load script on the same box.

### What a container actually uses

Peak memory from the container's cgroup (`memory.peak`), one command per fresh container with the harness's own flags (`--memory 1g --cpus 1`):

| Command | Peak MiB |
| :--- | ---: |
| idle container, `echo` | 4 |
| `python3` CPU loop (20M iterations) | 4 |
| `node` CPU loop (300M iterations) | 17 |
| `find / -xdev -type f` | 6 |
| `rg -c foo /` | 71 |
| `python3`, a list of 50M ints | 385 |
| `python3`, a 900 MiB bytearray | 905 |
| `python3`, a 1500 MiB bytearray | 1024, then killed at the limit (exit 137) |

A typical tool step is 4 to 71 MiB. A heavy one is a few hundred. The limit, 1 GiB, is reachable and is enforced per container. A gcc compile was not measured (the probe could not write its source file; not re-run).

### The cap

`MAX_SANDBOX_CONTAINERS` (default 8) bounds live containers. A container is made on a run's first `run_command` and kept until the run ends or idles out, so it counts runs that used a tool. When the box is full the next `run_command` waits up to `SANDBOX_WAIT_SECONDS` (60) for a slot, then fails with `no sandbox slot free`. The wait is recorded on the run as `sandbox_wait_ms`.

Why 8 and not 4: 4 is the worst-case arithmetic. 7.8 GiB total, about 1.1 GiB in use with everything up, up to 1.9 GiB for the JVM heap (no `-Xmx` is set, so it defaults to a quarter of RAM) leaves about 4.8 GiB, which is 4 containers that may each reach their 1 GiB limit. That is safe against every run allocating 900 MiB at once, and in the measured mix it cost about a fifth of the throughput at 32 runs. 8 did not: it matched the uncapped throughput. What 8 does not cover is eight containers all hitting 1 GiB together, which would need 8 GiB; nothing in the measured mix came near it.

### Curve with tool steps

Closed loop, 45 s per level, a rotation of four real tool steps (`echo`, the 385 MiB python, `rg` over `/`, the python CPU loop), so every run that is not waiting makes a container. Peak live containers is counted with `docker ps` once a second and, for the capped run, includes 2 containers left behind by runs that were interrupted by a restart earlier in the session, so read it as 4 plus 2.

Cap 4:

| Concurrent runs | Completed | Runs/min | p50 ms | p95 ms | Failures | Peak live containers | Peak CPU % | Min free RAM MiB | Peak load |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 4 | 28 | 34.2 | 6633 | 12872 | 0 | 6 | 100.0 | 6278 | 4.15 |
| 8 | 39 | 39.9 | 9853 | 18197 | 0 | 6 | 100.0 | 6228 | 5.09 |
| 16 | 51 | 47.3 | 14204 | 42285 | 0 | 6 | 100.0 | 6199 | 4.01 |
| 32 | 68 | 51.8 | 29889 | 64591 | 0 | 6 | 100.0 | 6218 | 4.88 |

Cap 8:

| Concurrent runs | Completed | Runs/min | p50 ms | p95 ms | Failures | Peak live containers | Peak CPU % | Min free RAM MiB | Peak load |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 8 | 47 | 34.7 | 8061 | 14829 | 0 | 8 | 100.0 | 5893 | 6.82 |
| 16 | 60 | 57.8 | 12927 | 25120 | 0 | 8 | 100.0 | 5849 | 10.25 |
| 32 | 83 | 67.2 | 16106 | 61621 | 0 | 8 | 100.0 | 5721 | 10.52 |

No cap (`MAX_SANDBOX_CONTAINERS=1000`), a watchdog ready to remove containers if free RAM fell under 700 MiB (it never fired):

| Concurrent runs | Completed | Runs/min | p50 ms | p95 ms | Failures | Peak live containers | Peak CPU % | Min free RAM MiB | Peak load |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 4 | 28 | 31.8 | 6332 | 12585 | 0 | 4 | 100.0 | 6266 | 3.53 |
| 8 | 49 | 30.4 | 8157 | 9826 | 0 | 8 | 100.0 | 5849 | 5.82 |
| 16 | 63 | 68.6 | 12795 | 15493 | 0 | 15 | 100.0 | 5514 | 14.03 |
| 32 | 64 | 66.7 | 26014 | 43322 | 0 | 17 | 100.0 | 4928 | 27.3 |

- Nothing failed at any level in either run, including 32 concurrent runs at the harness's cap of 32.
- CPU is what runs out first on this box: whole-box CPU peaked at 100 % at every level, with 2 vCPUs shared by the model-driven runs, the tool steps and the load script. Throughput stops growing at about 50 to 70 runs a minute.
- Memory did not run out with this mix. The uncapped run at 32 held 17 containers at its peak and never went below 4.9 GiB free. Load average reached 27 on 2 vCPUs.
- The cap 4 costs throughput on this mix: 51.8 runs/min at 32, against 66.7 with no cap, and p95 64.6 s against 43.3 s. It buys protection against the worst case, which this mix did not produce (one prompt in four allocates 385 MiB, none reaches 1 GiB).
- Cap 8 at 32 runs: 67.2 runs/min (no cap: 66.7), p50 16.1 s (26.0 s), p95 61.6 s (43.3 s), load average 10.5 (27.3), 8 containers. The median improved and the tail got longer: the runs that waited for a slot waited up to about a minute. No failures.
- Each level had 28 to 68 completed runs, which is a small sample; treat differences of a few runs per minute as noise.

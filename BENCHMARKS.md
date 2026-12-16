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

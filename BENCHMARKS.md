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


## Step 7: The run queue

- **Date:** 2026-12-17. Same t3.large. `MODEL_PROVIDER=stub` with a 3000 ms wait, so a run holds its slot for about 3 s and the box is not the limit; this measures admission, not the model or the sandbox. `MAX_CONCURRENT_RUNS` is 32. 30 s per level, closed loop, a refused client waits 1 s before it tries again.

Queue off (`MAX_QUEUED_RUNS=0`, the behaviour before this change):

| Concurrent clients | Completed | Runs/min | p50 ms | p95 ms | 200 | 429 | Peak CPU % |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 32 | 320 | 619.0 | 3039 | 3245 | 320 | 0 | 37.9 |
| 48 | 320 | 623.8 | 3022 | 3139 | 320 | 480 | 33.0 |
| 64 | 320 | 625.9 | 3015 | 3087 | 320 | 960 | 43.6 |
| 96 | 320 | 624.3 | 3020 | 3044 | 320 | 1920 | 41.2 |
| 128 | 320 | 621.7 | 3016 | 3053 | 320 | 2880 | 57.9 |

Queue on (`MAX_QUEUED_RUNS=64`, `RUN_QUEUE_WAIT_SECONDS=30`):

| Concurrent clients | Completed | Runs/min | p50 ms | p95 ms | 200 | 429 | Peak CPU % |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 32 | 320 | 619.6 | 3043 | 3211 | 320 | 0 | 41.3 |
| 48 | 336 | 606.1 | 3184 | 6020 | 336 | 0 | 33.5 |
| 64 | 352 | 632.3 | 6019 | 8946 | 352 | 0 | 27.8 |
| 96 | 384 | 633.5 | 9018 | 9094 | 384 | 0 | 29.1 |
| 128 | 384 | 632.9 | 9019 | 9106 | 384 | 960 | 54.5 |

- Throughput is the same with and without the queue, about 620 to 635 runs a minute, because 32 slots at 3 s a run is 640 a minute. The queue does not add capacity. It changes what a client above 32 sees.
- Without the queue every client above 32 is refused: 480 refusals at 48 clients, 960 at 64, 1920 at 96, 2880 at 128. With it, clients up to 96 (32 running and 64 waiting) have no refusal at all and a p50 of 3.0, 6.0 and 9.0 s: one more 3 s turn for each 32 clients ahead of them.
- At 128 clients the queue is full (32 running, 64 waiting), so the clients over the limit are refused with `Run queue is full (64 waiting)`: 960 refusals in 30 s, against 2880 with no queue.
- The queue is a wait, not extra capacity. With a real model a run holds its slot for seconds, and the same arithmetic applies.
- `GET /health` returns `active_runs`, `max_concurrent_runs`, `queued_runs` and `max_queued_runs`. Read once a second under 96 clients it showed 32 active and 64 queued on all six reads. A run that waited carries `queue_wait_ms` on `GET /runs/{id}`.


## Step 8: Streaming the model's output

- **Date:** 2026-12-17. Same t3.large, real model (`gpt-4o-mini`), `STREAM_MODEL_OUTPUT` on. One prompt (a 120 word description), 10 runs one after another, an SSE client on the same box timing `POST /chat` (async) to the first `delta` event and to `done`.

| Run | First delta s | Done s | Delta events |
| ---: | ---: | ---: | ---: |
| 1 | 4.38 | 6.64 | 134 |
| 2 | 1.01 | 3.25 | 135 |
| 3 | 0.54 | 2.81 | 122 |
| 4 | 0.61 | 2.82 | 124 |
| 5 | 0.70 | 3.10 | 126 |
| 6 | 0.52 | 2.76 | 129 |
| 7 | 0.59 | 2.93 | 125 |
| 8 | 0.71 | 3.14 | 134 |
| 9 | 0.51 | 2.51 | 123 |
| 10 | 0.90 | 3.01 | 124 |

- First delta: median 0.66 s, worst 4.38 s. Done: median 2.97 s, worst 6.64 s. Run 1 was the slow one on both, 4.38 s to the first delta, and the box had just restarted; I did not drop it.
- Without streaming the text shows up at the "done" time, so for this prompt a reader sees the first words about 2.3 s sooner at the median (2.31 s between the median first delta and the median done). That gap is the length of the answer, so it grows with longer answers and a slower model.
- The model is `gpt-4o-mini`, which does not send a reasoning summary, so only `text` deltas were observed; the `reasoning` path is covered by a unit test on a canned stream, not by a real model.
- Not measured: the cost of streaming on the harness under 32 concurrent runs.

## Step 9: The prebuilt sandbox image

- **Date:** 2026-12-17. Same t3.large. The image is `theharness-sandbox:latest`: 1.03 GB on disk, 220 MiB as a saved tarball.

### What the image costs on a box that does not have it

| Path | Measured | What it is |
| :--- | ---: | :--- |
| `docker build --no-cache sandbox/` | 148.3 s | a box building the Dockerfile from nothing |
| `docker load` of the saved tarball | 12.5 s | a box with the tarball `sandbox/build.sh --save` wrote |
| `docker image inspect` | 0.05 s | a box that already has the image |

- The tarball is 230,760,448 bytes and `docker save` takes 7.8 s, paid once, wherever the image is built.
- Loading instead of building is 135.8 s less wall clock for the same image: 12.5 s against 148.3 s.
- A rebuild on a box that has built this Dockerfile before is a layer-cache hit and takes seconds. The 148.3 s figure is the cold case, which is what a new box pays.
- These are one-shot figures, not a distribution: one build, one save, one load, on a box that was otherwise idle.

### What it does to startup

- Nothing, and that is structural rather than lucky: `startup_ms` runs from the moment a run is admitted to the moment its container is ready, and the image check happens when the process starts, before any run exists. One `docker image inspect` per process.
- The app says what it did. On the deployed box it logged `sandbox image theharness-sandbox:latest was already on the box (51 ms)`.
- Re-run on the deployed main after the change, 12 sequential real-model runs (`bench/results/startup-after-prebuilt-image.json`): `startup_ms` median 2269.5 ms, best 2018 ms, worst 25662 ms; container-only median 263 ms, worst 373 ms. Step 5 measured median 2277 ms, best 2185 ms, worst 30375 ms, container-only median 258 ms. The medians are 7.5 ms apart, which is inside the noise of one series: startup did not move. The single 25.7 s run is one slow model call, the same shape as the 30.4 s run in step 5, and the container in it took 263 ms.

## Step 10: The clone cache

- **Date:** 2026-12-17. Same t3.large. `git_clone` clones from a local mirror when this host has fetched that repository inside `CLONE_CACHE_TTL_SECONDS`. Three reps each, median, with the flags the tool uses (`--depth 1 --single-branch --no-tags --no-recurse-submodules`). `bench/clonecache.py`, results in `bench/results/clone-cache.json`.

| Repository | Direct clone | From the mirror | Speedup | Mirror on disk | First fetch |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `octocat/Hello-World` | 784 ms | 35 ms | 22.4x | 20.9 MB | 2.7 s |
| `pallets/flask` | 1020 ms | 125 ms | 8.2x | 38.6 MB | 5.7 s |

- The first clone of a repository now pays for the mirror as well: 2.7 s and 5.7 s against 0.78 s and 1.0 s direct, so the run that first clones a repository is about 2 s to 4.7 s slower and every later clone of it inside the TTL is 8 to 22 times faster.
- The mirror holds the full history, so it costs disk: 21 MB and 39 MB here, against the 29 KB and 2.6 MB shallow clone the run actually gets.
- A clone served from the mirror can lag the remote by up to `CLONE_CACHE_TTL_SECONDS` (300 s by default). That is the trade, and it is why the TTL is short.
- A mirror that cannot be made or refreshed falls back to a direct clone, so a cache problem costs the cache, not the clone.
- This does not touch `startup_ms`: it changes only what a run that calls `git_clone` waits for. A run that never clones is unaffected, and nothing here is in the admission-to-container path.
## Step 11: 100 concurrent runs, on 8 vCPU

- **Date:** 2026-12-17. m7i.2xlarge: 8 vCPU, 32 GB (31.5 GB usable), in ap-south-1. Every earlier step ran on a t3.large with 2 vCPU, so these are the first numbers here above 32 concurrent. Raw results: `bench/results/curve-stub-c7d49a34.json`, `bench/results/curve-real-19678c0e.json`, `bench/results/startup-cold-8-65d7f908.json`.

### The stub curve, 45 s at each level

`MODEL_PROVIDER=stub`, the mixed tool-heavy prompt, closed loop, 45 s per level.

| Concurrent clients | Completed | Runs/min | p50 ms | p95 ms | Peak CPU % | Peak containers | Lowest free RAM (MB) | Failures |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 4 | 145 | 190.8 | 1228 | 1626 | 33.0 | 4 | 29,007 | 0 |
| 16 | 351 | 448.4 | 2236 | 2802 | 99.4 | 13 | 28,860 | 0 |
| 32 | 364 | 452.6 | 4052 | 5414 | 99.9 | 22 | 28,123 | 0 |
| 64 | 390 | 458.5 | 8000 | 11225 | 100 | 42 | 27,414 | 0 |
| 100 | 435 | 466.2 | 12579 | 16081 | 99.9 | 76 | 26,741 | 0 |

- 100 concurrent runs held: 435 runs completed in 56 s, 466.2 runs a minute, p50 12.6 s, p95 16.1 s, zero failures, 76 containers alive at the peak, and 26,741 MB still free on a box with about 31.5 GB usable.
- CPU is the limit, and it is reached at 16 concurrent: 99.4 % there, and every level above it sits at 99.9 to 100 %. Throughput plateaus with it, 448 to 466 runs a minute from 16 clients up, so the concurrency past 16 buys latency rather than throughput: p50 goes from 2.2 s at 16 clients to 12.6 s at 100.
- Memory was never close to being the constraint: the lowest figure in the whole run was 26,741 MB free at 100 concurrent, against 29,007 MB at 4.

### The real model, same box

`gpt-4o-mini`, the same mixed prompt, two levels.

| Concurrent clients | Completed | Runs/min | p50 ms | p95 ms | Peak CPU % | Peak containers | Lowest free RAM (MB) | Failures |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 32 | 285 | 337.2 | 5229 | 8008 | 98.6 | 21 | 28,493 | 0 |
| 100 | 369 | 371.9 | 14777 | 18565 | 99.9 | 69 | 25,311 | 0 |

- 100 concurrent runs held with the real model as well: 369 runs in 59.5 s, 371.9 a minute, p50 14.8 s, p95 18.6 s, zero failures.
- The real model is slower than the stub at the same concurrency, 371.9 against 466.2 runs a minute at 100, and that difference is the model call inside the run rather than the harness.

### What the stub numbers do and do not measure

The stub levels ran a benchmark-only patch that scripts a `run_command` call into the stub's answer, so every stub run takes the sandbox path instead of answering with text and stopping. That is what makes them comparable to a tool-heavy run, and it is also the limit of what they show: they measure the harness and the sandbox path with the model taken out of the picture, not a real agent. The real-model levels at 32 and 100 did not use that patch. Neither curve says anything about how a real agent behaves at 100 concurrent, where each tool call depends on what the model said before it.

### Cold host

- The first start on a box with no sandbox image took 90.3 s, most of it building that image. That figure is from the benchmark run's own log, not from the three result files here.
- With the image in place, 8 sequential runs on that cold host measured admitted-to-sandbox-ready at a median of 399.5 ms, best 395 ms, worst 450 ms, and `sandbox_only_ms` at a median of 146.5 ms, best 142 ms, worst 159 ms. All 8 made a container.

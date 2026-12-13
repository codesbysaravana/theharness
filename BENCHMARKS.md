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

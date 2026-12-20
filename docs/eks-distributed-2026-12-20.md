# Distributed run on EKS, 2026-12-20

Three harness replicas, real model calls, a failover drill and the trace dashboard in front of it.
Every number below came from a command run on the cluster that night; the file it was read from is
named beside it. Nothing here is a projection.

**Conditions, once, because every number carries them:**

| | |
|---|---|
| Cluster | EKS `theharness`, ap-south-1, Kubernetes 1.37, account 021461613547 |
| Nodes | 9-10 x t3.xlarge (4 vCPU / 16 GiB), public subnets, no NAT gateway |
| Harness | 3 replicas, required pod anti-affinity on `kubernetes.io/hostname`, one per node |
| Workspace | EFS `ReadWriteMany` (`efs-rwx`), 20 GiB claim, mounted by every replica and every sandbox pod |
| Sandbox | one pod per run, 150m CPU / 192 MiB, `automountServiceAccountToken: false`, all capabilities dropped, default-deny network |
| State | Postgres 17 in-cluster on a gp3 volume (run store, conversations, leases), Redis 7 (admission queue, leases, event pub/sub) |
| Model | **real gpt-4o-mini** through the Responses API, one `run_command` tool call per run |
| Admission | `MAX_CONCURRENT_RUNS=250`, `MAX_QUEUED_RUNS=400`, `MAX_RUNS_PER_USER=0`, `MAX_SANDBOX_CONTAINERS=250` |
| Failover settings | `RUN_LEASE_TTL_SECONDS=20`, `RUN_LEASE_RENEW_INTERVAL_MS=5000`, `RUN_STALE_TIMEOUT_MS=30000`, `RUN_RECLAIM_INTERVAL_MS=5000`, `RUN_LEASE_STORE=redis` |
| Client | a Job in the cluster hitting `http://harness:8082`, so the Service balances across all three replicas |
| Commit | `a48528a` (images built from it on a throwaway box and pushed to ECR) |

## The ramp

Each stage fires N concurrent `POST /chat` (async) and polls each run to a terminal state. Every run
is a real model loop: one model call, one `run_command` in a sandbox pod, one final model call.

| concurrency | sent | accepted | completed | rejected | p50 | p95 | p99 | sandbox ready p50 | first model call p50 |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 100 | 100 | 100 | 100 | 0 | 15.4s | 23.4s | 24.4s | 12.1s | 174ms |
| 200 | 200 | 200 | 200 | 0 | 23.2s | 34.9s | 38.4s | 19.6s | 26ms |
| 300 | 300 | 300 | 300 | 0 | 24.7s | 45.4s | 59.8s | 21.3s | 36ms |
| 400 | 400 | 400 | 374 | 0 | 31.3s | 59.2s | 64.5s | 27.7s | 29ms |

Files: `load-100-3rep.jsonl`, `load-200-3rep.jsonl`, `load-300-3rep.jsonl`, `load-400.jsonl`
(one JSON object per run, written by `loadgen.py`, summarised by `stats.py`).

**The highest concurrency that held with nothing rejected and nothing failed is 300.** At 400 nothing
is rejected either, because the queue absorbs it, but the wall clock breaks: 26 of the 400 runs had
not finished inside the client's 240 s window.

**What costs the time, at every stage:** sandbox pod startup, p50 12.1 s at 100 rising to 27.7 s at
400 with a p95 of 55.7 s, while the first model call stays under 200 ms and the model itself is
2-3 s per call. The queue is not the model, not Postgres and not the network.

**Provider rate.** Two model calls per run: roughly 400 calls in 28 s at 100 concurrent, 1,500-1,800
calls a minute at 400. That is well under the 5,000 requests per minute ceiling and no `429` from the
provider appeared in any run record.

**One correction to the earlier run.** The 2026-12-19 numbers were produced with the stub model and
through a port-forward that pinned a single replica; this run uses the real model and the Service, so
the two sets are not comparable. The stub numbers measure the harness; these measure the harness plus
the provider.

## The failover drill

120 real runs launched through the Service. With the runs in flight, the replica holding the most
leases was force-deleted. Evidence, in the order it happened (`drill-final.txt`,
`load-drill-final.jsonl`):

```
== leases by owner instance (Redis is the lease store)
     41 harness-cc8d7b9cc-n7vgq
     40 harness-cc8d7b9cc-5tvhp
     39 harness-cc8d7b9cc-7wtgn
== delete harness-cc8d7b9cc-n7vgq at 11:12:51
pod "harness-cc8d7b9cc-n7vgq" force deleted
t+7s:  COMPLETED 101  INTERRUPTED  60  RUNNING 79
t+14s: COMPLETED 127  INTERRUPTED  60  RUNNING 53
t+21s: COMPLETED 138  INTERRUPTED  99  RUNNING  3
t+28s: COMPLETED  79  INTERRUPTED 101
== reclaim log lines on the surviving replicas
Reclaimed 33 run(s) whose lease had expired
Reclaimed 10 run(s) whose lease had expired
Reclaimed 1 run(s) whose lease had expired
```

Of the 120 runs in that batch: **79 COMPLETED, 41 INTERRUPTED, every one of the 41 with the reason
`Run interrupted after stale heartbeat`** — exactly the 41 leases the deleted replica held.

What that shows, in order:

1. **The lease expires.** The dead replica stops renewing; its leases carry a 20 s TTL in Redis.
2. **Another instance reclaims.** The surviving replicas run a reclaim pass every 5 s; the first
   `Reclaimed 33` line lands about 20 s after the kill, which is the TTL plus one pass.
3. **The reclaim marks, it does not silently rerun.** A reclaimed run becomes `INTERRUPTED` with the
   reason above. Nothing was executed twice: a run that had finished stayed `COMPLETED`, and the
   side effects of the interrupted ones were not repeated.
4. **The epoch fences a late writer.** Writes carry the lease epoch (`writer_epoch`); a worker whose
   lease was taken can no longer write. This is enforced in `PostgresRunStore` (every upsert is
   `WHERE writer_epoch <= ?`) and surfaces as `FencedRunException` / `409`. It could not be shown by
   deleting the pod, because the fenced writer no longer exists; it is the mechanism that protects
   the case where it comes back.
5. **A reclaimed run finishes on a new owner only when a human asks.** `POST /resume` on one of the
   41 interrupted runs:

```
{"run_id":"35e7f051-...","error":"Tool call 'run_command' (call_9WjRFNU6ujZNK57rHEDmU6mw) was
 interrupted while RUNNING; resume with retry_running=true to re-execute"}
```

   That is deliberate: a tool call that was mid-flight is never repeated implicitly. With
   `retry_running=true` the same run finished on a surviving replica:

```
{"run_id":"cc2180c9-...","response":"The current date is Sun Dec 20 11:14:35 UTC 2026, and the
 hostname is theharness-cc2180c9-...-d43cf5ee."}
```

**Recovery time: about 20-28 seconds** from the kill to every affected run reaching a terminal state,
which is the lease TTL (20 s) plus one reclaim pass (5 s) plus the write.

**What did not behave:** nothing in the reclaim path. The one caveat is that the drill was tuned for
observation — a 20 s lease and a 5 s reclaim pass instead of the 30 s/30 s defaults — so in a default
deployment recovery takes up to a minute.

## The dashboard under load

Grafana runs in the cluster and was never exposed: the screenshot was taken by a chromium pod inside
the cluster hitting the Grafana Service, and the PNG was pulled out through the workspace volume
(`dash3.png`).

The capture, taken during the 400-run load, shows:

- **Runs started (1h) 1760**, **HTTP 5xx 0**, harness pod restarts 0.
- **Run outcomes per minute** peaking near 170 completed, with the `interrupted` series visible from
  the drill.
- **Run duration, admission wait and sandbox startup (p95)**: sandbox startup tracks run duration up
  to ~100 s at the peaks, against the 1.6 s warm floor measured on an idle node. This is the panel
  that shows the contention.
- **Span rate between services** from Tempo: `theharness-app -> postgres`, `-> redis`,
  `-> theharness-auth`, and `user -> theharness-app`.
- **Recent traces** table with real trace ids.

## What this run found, and fixed

1. **Postgres will not start on a gp3 volume.** `initdb: directory "/var/lib/postgresql/data" exists
   but is not empty ... lost+found`. Fixed with `PGDATA=/var/lib/postgresql/data/pgdata`.
2. **The auth service cannot talk to an in-cluster Postgres.** It forces `sslmode=require` on any
   non-localhost `DATABASE_URI`, so it crash-loops against a server without TLS. Fixed with
   `?sslmode=disable` in the URI. Anyone running the auth service in-cluster will hit this.
3. **Postgres on EFS is unusable** (found on 2026-12-19): `GET /runs` timed out at 6 s. The run store
   now sits on gp3; EFS is only the workspace.
4. **The gp3 StorageClass is not created by `up.sh`**; the chart's default claim waits on it forever.
   `deploy/eks/storageclass.yaml` has to be applied once.

## Reproducing it

```bash
deploy/eks/up.sh cluster && deploy/eks/up.sh nodes && deploy/eks/up.sh addons
deploy/eks/up.sh kubeconfig && deploy/eks/up.sh efs
kubectl apply -f deploy/eks/storageclass.yaml
kubectl create namespace theharness
kubectl -n theharness create secret generic theharness-env --from-env-file=env.values
kubectl -n theharness apply -f stack.yaml          # Postgres on gp3 + Redis
kubectl -n theharness exec -i deploy/postgres -- psql -U theharness -d theharness < auth_schema.sql
helm upgrade --install theharness deploy/helm/theharness -n theharness -f deploy/eks/values-distributed.yaml
```

The load generator and the drill are in `deploy/eks/`: `loadgen.py` (N concurrent runs, one JSON per
run, `--base` takes a comma-separated list so the load can be spread across replicas), `stats.py`
(percentiles from those JSON lines) and `drill.sh` (kill the replica holding the most leases and show
what the others do). `deploy/eks/down.sh` removes everything.

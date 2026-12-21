# Sandbox startup, split and cut, 2026-12-21

The 2026-12-20 run left one bad number: sandbox pod ready p50 12.1s at 100 concurrent and 27.7s at
400, p95 55.7s, against a 1.6s warm floor. This is what that number is made of, and the one change
that came out of it.

**Conditions, once, because every number below carries them:**

| | |
|---|---|
| Cluster | EKS `theharness`, ap-south-1, Kubernetes 1.37, account 021461613547 |
| Nodes | 10 x t3.xlarge (4 vCPU / 16 GiB), public subnets, no NAT gateway |
| Harness | 3 replicas, required pod anti-affinity on `kubernetes.io/hostname` |
| Workspace | EFS `ReadWriteMany` (`efs-rwx`), 20 GiB claim, mounted by every replica and every sandbox pod |
| Sandbox | one pod per run, `automountServiceAccountToken: false`, all capabilities dropped, default-deny network |
| State | Postgres 17 in-cluster on gp3, Redis 7 |
| Model | **stub**, `STUB_MODEL_DELAY_MS=2500`, one `run_command` per run. Not the real provider |
| Admission | `MAX_CONCURRENT_RUNS=250`, `MAX_QUEUED_RUNS=400`, `MAX_SANDBOX_CONTAINERS=250` |
| Client | a Job in the cluster hitting `http://harness:8082` through the Service |

**These are not comparable to the 2026-12-20 numbers.** That run used the real model; this one uses the
stub at a fixed 2.5s per call, which is the same one-tool-per-run shape but a different provider cost.
Every table here is before-and-after under identical conditions, and that is what the comparison
between them is worth.

## What the number is made of

Each run now records one event, `sandbox startup phases`, carrying the timestamps the cluster itself
reported for its pod: the pod's creationTimestamp, its PodScheduled and Ready conditions, its
container's startedAt, and the events the scheduler and the kubelet wrote for it, read at
`events.k8s.io` microsecond `eventTime` where present. On this side it also records when the harness
asked for the pod, when the create returned, and when the wait for Ready returned.

`startup_ms` on the run record is admitted-to-sandbox-ready, which includes the model calls before the
first tool call; the phases below are the pod only, from request to ready.

**Before, 100 concurrent** (100 sent, 100 completed):

| phase | p50 | p95 |
|---|---:|---:|
| harness `kubectl apply` | 1833ms | 3535ms |
| scheduler | 0ms | 1000ms |
| container create | 0ms | 0ms |
| container start | 0ms | 1000ms |
| ready | 0ms | 0ms |
| **request to ready** | **4762ms** | **8277ms** |

`startup_ms` for the same stage: p50 11773ms, p95 18134ms.

**Before, 400 concurrent** (400 sent, 270 completed inside the client window):

| measure | p50 | p95 |
|---|---:|---:|
| harness `kubectl apply` | 3432ms | 8152ms |
| `startup_ms` | 17159ms | 37252ms |

## What dominated, and what was done

The largest single phase was not the cluster. It was the harness's own `kubectl apply`: 1.8s p50 at
100 concurrent and 3.4s p50 at 400, before the scheduler had seen the pod. Every run spawned three
kubectl processes - a `get` to discover the pod did not exist, an `apply`, and a `wait` - and at four
hundred concurrent runs that is twelve hundred processes and round trips against the API server. The
ramp shows it as an observer effect too: the same 400-run stage took 72.5s with one kubectl per pod
and 255s with three.

Two changes, in one commit:

1. **One process fewer, and no wasted read.** The pod's name is derived from the run id, so a `create`
   that answers `AlreadyExists` *is* the adoption path. The pre-check `get` is gone from the happy
   path; the read now happens only when there really is a pod to look at, and a dead leftover is still
   replaced.
2. **The request is no longer the limit.** 150m x 400 asks for 60 vCPU on a cluster with 39
   allocatable, so pods queue for capacity. `SANDBOX_CPU_REQUEST` now sets the request separately
   (50m here) and the limit stays at `SANDBOX_CPUS`.

## After

**100 concurrent** (100 sent, 100 completed):

| | before | after | change |
|---|---:|---:|---:|
| `startup_ms` p50 | 11773ms | 9877ms | -1896ms |
| `startup_ms` p95 | 18134ms | 15166ms | -2968ms |
| `kubectl apply` p50 | 1833ms | 1344ms | -489ms |
| `kubectl apply` p95 | 3535ms | 1659ms | -1876ms |

**400 concurrent**:

| | before | after |
|---|---:|---:|
| completed inside the client window | 270 / 400 | 400 / 400 |
| `startup_ms` p50 | 17159ms | 17284ms |
| `startup_ms` p95 | 37252ms | 53156ms |

Read the 400 row honestly: the p50 did not move, and the before p95 was measured on the 270 runs that
finished while the other 130 were still going, so the two p95s are not comparable and the after p95 is
the first honest one at that stage. What did change at 400 is that the stage now completes: nothing is
left running past the client window. The scheduling change is the plausible reason - 400 pods at 50m
fit where 400 at 150m did not - but this run does not prove it, because the request change and the
kubectl change landed together.

## What this does not measure

- **Image pull.** No `Pulling` event appeared in either stage: the nodes already had the sandbox image
  from an earlier ramp. The cold-node case, which the 2026-12-20 doc's warm-floor comparison turns on,
  is not represented here. Forcing it needs a fresh image tag per run or a rebuilt node group.
- **The EFS mount.** It happens inside the kubelet's volume setup, between `Scheduled` and the
  container being created, and the cluster reports no event for it. What is left in that gap after the
  image and the runtime is its upper bound, not its measurement.
- **A real model.** See the conditions table.

## Reproducing it

```bash
deploy/eks/up.sh cluster && deploy/eks/up.sh nodes && deploy/eks/up.sh addons
deploy/eks/up.sh kubeconfig && deploy/eks/up.sh efs
kubectl apply -f deploy/eks/storageclass.yaml
kubectl create namespace theharness
kubectl -n theharness create secret generic theharness-env --from-env-file=env.values
kubectl -n theharness apply -f deploy/eks/stack-distributed.yaml
helm upgrade --install theharness deploy/helm/theharness -n theharness -f deploy/eks/values-distributed.yaml
kubectl -n theharness create configmap loadgen --from-file=loadgen.py=deploy/eks/loadgen.py
# the Job in this doc's conditions table, then:
deploy/eks/stats.py load-100.jsonl          # the totals
deploy/eks/phases.py load-100.jsonl         # the split
```

`phases.py` reads the phase event off each run record. When the event lands after the client's last
poll it is still in the database, so the same numbers can be read with:

```sql
select percentile_disc(0.5) within group (order by
         (substring(meta from '"ready_ms":(-?[0-9]+)'))::bigint
       - (substring(meta from '"requested_ms":(-?[0-9]+)'))::bigint)
from run_events where label = 'sandbox startup phases';
```

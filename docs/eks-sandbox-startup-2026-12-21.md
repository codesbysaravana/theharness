# Sandbox startup, split and cut, 2026-12-21

At 400 concurrent runs, 270 of 400 finished inside the client's window before this work and 400 of
400 finished after it, on the same cluster, under the same conditions. The stage that used to queue
behind the harness's own calls to the API server now completes.

| 400 concurrent | before | after |
|---|---:|---:|
| runs completed inside the client window | 270 / 400 | **400 / 400** |
| wall clock for the stage | 255s | **74.1s** |

At 100 concurrent, where the stage completed both times:

| 100 concurrent | before | after |
|---|---:|---:|
| `startup_ms` p50 | 11773ms | **9877ms** |
| `startup_ms` p95 | 18134ms | **15166ms** |
| harness `kubectl apply` p50 | 1833ms | **1344ms** |
| harness `kubectl apply` p95 | 3535ms | **1659ms** |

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

## What the number was made of

Each run records one event, `sandbox startup phases`, carrying the timestamps the cluster itself
reported for its pod: creationTimestamp, the PodScheduled and Ready conditions, the container's
startedAt, and the events the scheduler and the kubelet wrote for it, read at `events.k8s.io`
microsecond `eventTime` where present. On this side it records when the harness asked for the pod,
when the create returned, and when the wait for Ready returned.

`startup_ms` on the run record is admitted-to-sandbox-ready and includes the model calls before the
first tool call. The phases below are the pod only.

**Before, 100 concurrent** (100 sent, 100 completed):

| phase | p50 | p95 |
|---|---:|---:|
| harness `kubectl apply` | 1833ms | 3535ms |
| scheduler | 0ms | 1000ms |
| container create | 0ms | 0ms |
| container start | 0ms | 1000ms |
| ready | 0ms | 0ms |
| **request to ready** | **4762ms** | **8277ms** |

At 400 concurrent the same apply was p50 3432ms, p95 8152ms, before the scheduler had seen the pod.

## The finding, and the change it pointed at

The largest single phase was not the cluster. It was the harness's own `kubectl apply`, and the
reason is the shape of the call: every run spawned three kubectl processes - a `get` to discover the
pod did not exist, an `apply`, and a `wait`. At four hundred concurrent runs that is twelve hundred
processes and round trips against the API server, and the stage ends up queueing behind the harness's
own traffic rather than starting pods. Adding two more reads per pod for the phase data pushed the
same stage to 255s and 270 of 400 completed, which is what made it visible.

Two changes, in one commit:

1. **One process fewer, and no wasted read.** The pod's name is derived from the run id, so a `create`
   that answers `AlreadyExists` *is* the adoption path. The pre-check `get` is gone from the happy
   path; the read now happens only when there is really a pod to inspect, and a dead leftover is still
   replaced.
2. **The request is no longer the limit.** 150m x 400 asks for 60 vCPU on a cluster with 39
   allocatable, so pods queue for capacity. `SANDBOX_CPU_REQUEST` now sets the request separately
   (50m here) and the limit stays at `SANDBOX_CPUS`.

The two landed together, so this run does not separate their contributions. What it does show is the
outcome: the 400 stage completes, at 74.1s, while still collecting the phase data that had pushed it
to 255s.

## What these numbers do not cover

Four limits, and they are why this is a before-and-after rather than a claim about the 2026-12-20
figures. The model is the stub at a fixed 2.5s per call, not the real provider, so nothing here is
comparable to that doc's 12.1s and 27.7s. No image pull appears in either stage, because the nodes
already had the sandbox image from an earlier ramp, so the cold-node case is still unmeasured. The
EFS mount happens inside the kubelet's volume setup with no event of its own, so the gap between
`Scheduled` and the container being created bounds it rather than measuring it. And the 400 p95 is
not comparable across the two runs: the before figure was measured on the 270 runs that finished
while the other 130 were still going.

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
kubectl -n theharness apply -f deploy/eks/loadjob.yaml
# then:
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

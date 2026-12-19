# Measured on EKS, 2026-12-20

Every number here was produced on a live EKS cluster in `ap-south-1` on the night of 2026-12-19/20,
against commit `aebbe7b` for the checks and `2b4f893` for the console check, and read from the
commands shown beside it. Nothing here is a projection.

**The conditions, once, because every number below carries them:**

| | |
|---|---|
| Cluster | EKS `theharness`, Kubernetes v1.37.3-eks-609cc31, ap-south-1 |
| Nodes (checks) | 2 x t3.large, 2 vCPU / 8 GiB each, one in ap-south-1a and one in ap-south-1b |
| Nodes (load) | 6 x t3.xlarge, 4 vCPU / 16 GiB each |
| Harness | 2 replicas, one per node, required pod anti-affinity on `kubernetes.io/hostname` |
| Workspace | EFS, `ReadWriteMany`, `efs-rwx` StorageClass, 20 GiB claim, mounted by both replicas and every sandbox pod |
| Sandbox | one pod per run, 1 CPU / 1 GiB (checks) or 1 CPU / 256 MiB (load), `automountServiceAccountToken: false`, all capabilities dropped |
| State | Postgres 17 (run store, conversations, leases) and Redis 7 (admission queue, leases, event pub/sub) |
| Model provider | **stub**: no network, no tokens spent, one `run_command` per run. The numbers measure the harness and the cluster, not a model |
| Console | `theharness/web` served by nginx in the cluster, NodePort 30080 |

## The checks

Each line is what was run and what it printed. They are the checks a stranger would want before
believing the Kubernetes path works.

**1. Cluster exists, both nodes Ready, in different zones.**
```
$ kubectl get nodes -o custom-columns='NAME:.metadata.name,STATUS:.status.conditions[-1].type,AZ:.metadata.labels.topology\.kubernetes\.io/zone'
ip-172-31-15-217...   Ready   ap-south-1b
ip-172-31-47-148...   Ready   ap-south-1a
```

**2. Two harness replicas, one per node.**
```
harness-...-g2c9b   1/1   Running   ip-172-31-47-148 (ap-south-1a)
harness-...-jd4t5   1/1   Running   ip-172-31-15-217 (ap-south-1b)
```

**3. A run's sandbox pod lands on a different node from the replica that admitted it.** Three
concurrent runs through replica A, with the node filled so the scheduler had to move one:
```
theharness-14e3e25f-...   ip-172-31-47-148 (1a)   Running
theharness-74b9d05c-...   <none>                  Pending
theharness-a0ccc065-...   ip-172-31-15-217 (1b)   Running
```
The harness pod carries no `SANDBOX_NODE_NAME`, the sandbox pods carry no nodeSelector and no
affinity: placement is the scheduler's choice, and with a ReadWriteMany claim it is free to be either
node.

**4. A file written by a sandbox on one node is read by a sandbox on the other.** Run 1 wrote
`hello.txt` from a sandbox on 1a; a pod holding one CPU on 1a pushed run 2's sandbox to 1b, where:
```
$ kubectl exec theharness-a03236b3-... -- cat /workspace/hello.txt
hi
hi
$ kubectl exec theharness-a03236b3-... -- cat /workspace/side-effects.log
side-effect
side-effect
```
Two lines: the first from 1a, the second from 1b. The EFS claim is genuinely shared.

**5. A run admitted on one replica streams its trace to a client on the other.**
```
$ curl -N http://<replica B>:8082/runs/45978519-.../events
id: 7  event: snapshot  data: {"status":"RUNNING","step":1,...}
id: 8  event: update    data: {... "startup_ms":1596 ...}
id: 9  event: update    data: {... "kind":"stdout","meta":"hi\n" ...}
event count: 9
```

**6. The admission cap holds across the cluster, not per replica.** Six concurrent runs split three
and three across both replicas with `MAX_CONCURRENT_RUNS=4`:
```
{"status":"ok","active_runs":4,"max_concurrent_runs":4,"queued_runs":2,"max_queued_runs":64}
final codes: A=200 200 200  B=200 200 200
```
Four active cluster-wide, two queued, all six completed.

**7. A run that loses its replica finishes on the other one without repeating its side effect.**
Replica A was deleted mid-run; `/resume` on replica B:
```
status: COMPLETED   total_ms: 62299   error: null
events: step 1 -> POST /v1/responses -> run_command -> step 2 -> POST /v1/responses -> output_text
$ kubectl exec ws-reader2 -- wc -l /data/workspaces/conversations/f4639b58-.../side-effects.log
1
```
One line: the command that appends to that file ran exactly once. Killing during the tool call instead
gives `Tool call 'run_command' (...) was interrupted while RUNNING; resume with retry_running=true to
re-execute` and the run ends FAILED: a call that was mid-flight is never silently repeated.

**8. The console, served in the cluster and driven in a browser.** Signed up through the UI, created a
conversation, watched the run live (`queued`, `turn 1`, `working on it`, `running 1/12`), then the
finished trace:
```
completed 30.19s  gpt-4o-mini   events 6   tokens 2,176   cost $0.000384   elapsed 30.19s
step 1   POST /v1/responses 15.00s
         write_file {"path":"hello.txt","content":"hi from the sandbox\n"}   55ms
         1 FILE  +1  −0   hello.txt ADDED   +1 hi from the sandbox
step 2   POST /v1/responses 15.00s   output_text
```

**9. The sandbox pod's network is closed.** With the VPC CNI policy agent enabled:
```
$ kubectl exec net-probe -- curl -s -m 8 https://api.openai.com/v1/models
000   exit=28 (timeout)
$ kubectl exec net-probe -- curl -s -m 5 http://169.254.169.254/latest/meta-data/
000   exit=28 (timeout)
$ kubectl exec net-probe -- getent hosts github.com
no resolution
```
Before the agent was enabled the same probe reached the internet and the metadata endpoint, so the
chart's NetworkPolicy was inert on EKS until the CNI was told to enforce it. The install path now
enables it.

## The load ramp

Client: the build box, 6 x t3.xlarge nodes, `MAX_CONCURRENT_RUNS=200`, `MAX_SANDBOX_CONTAINERS=200`,
`sandbox memory 256Mi`, stub provider with one `run_command` per run, 90s client timeout so a timeout
means a run that did not finish rather than a slow one. Each stage fires N concurrent `POST /chat`
and waits for all of them.

| concurrency | sent | HTTP 200 | other | p50 | p95 | p99 | max |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 32 | 32 | 32 | 0 | 10.87s | 16.94s | 18.06s | 18.06s |
| 64 | 64 | 64 | 0 | 15.78s | 29.17s | 30.68s | 31.78s |
| 100 | 100 | 100 | 0 | 23.54s | 42.05s | 43.64s | 43.71s |
| 200 | 200 | 200 | 0 | 45.51s | 62.41s | 63.14s | 76.25s |

**The highest concurrency that held is 200, the configured cap, with 200 of 200 runs completing.**
Nothing was rejected, because the admission queue (400 deep) absorbs what the cap cannot start at
once.

**Where it first degrades, and what the binding constraint is.** Latency grows roughly linearly with
concurrency, and the run records say why: at 200 concurrent the time from "this run needs a sandbox"
to "the sandbox pod is ready" (`startup_ms`) is **61-75s**, while the time to the first tool call stays
at **~600ms**. The queue is not the model, not Postgres, and not the network: it is sandbox pod
startup, which at that rate means scheduling plus image pull plus the EFS mount on a node that has not
run that image yet. At low concurrency the same figure is 1.6s, because the pod is warm.

That is the honest headline: **200 concurrent runs on six t3.xlarge, all completed, p50 45.5s, and the
thing that costs the time is starting 200 sandbox pods, not the harness.**

## What this test found

Each of these was found by running the checks above, fixed, and re-checked:

- The startup sweep deleted a peer replica's live sandbox. Two replicas, one sweeps at boot, the other
  loses a run mid-flight.
- The chart's NetworkPolicy was inert on EKS until the VPC CNI policy agent was enabled, so sandbox
  pods had full egress to the internet and to the instance metadata endpoint.
- A `RollingUpdate` deadlocks when two replicas with required anti-affinity have exactly two nodes: the
  surge pod has nowhere to be scheduled and sits Pending forever. `maxSurge: 0, maxUnavailable: 1`.
- The EFS CSI driver needs Pod Identity credentials; attaching the policy to the node role does nothing
  for the controller pod.
- The auth service does not create its own schema, so a fresh database rejects every signup until
  `auth_schema.sql` is applied by hand.
- Postgres on EFS is too slow to serve the run store: `GET /runs` timed out at 6s and a harness pod
  took minutes to start.

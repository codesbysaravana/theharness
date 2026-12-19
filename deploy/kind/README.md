# theharness on kind

One cluster on one machine, with nothing external: no cloud account, no managed control plane, no
database service. This is the path to run the Kubernetes shape of the harness (sandbox = one pod per
run) and to see the multi-instance behaviour with your own eyes before anything is rented.

```
namespace theharness
  harness  (2 pods)   -> Service harness:8082
  auth     (1 pod)    -> Service auth:8081
  console  (1 pod)    -> Service console:80  (NodePort 30080 -> localhost:8080)
  postgres (1 pod)    -> the run store, conversations, leases
  redis    (1 pod)    -> admission queue, leases, event pub/sub
  theharness-<run>-<hash>  (one pod per run, created and deleted by the harness)
```

## Requirements

`docker`, `kind`, `kubectl`, `helm`. About 4 GB of RAM free: the kind node, two JVMs, Postgres and
Redis fit comfortably; a running sandbox pod is capped at `SANDBOX_MEMORY` (1 GiB default).

## Run it

```bash
deploy/kind/up.sh          # cluster, images, Postgres, Redis, secret, chart, both replicas Ready
```

The script builds `theharness/app`, `theharness/auth`, `theharness/sandbox` and `theharness/web` from
this tree, loads them into the node, and installs the chart with `deploy/kind/values.yaml`
(`sandbox.backend=kubernetes`, `harness.replicas=2`, console on). The model provider is the stub, so
runs cost nothing and behave the same every time; `MODEL_PROVIDER=openai OPENAI_API_KEY=... deploy/kind/up.sh`
switches to a real model.

Then open <http://localhost:8080> for the console.

## What to check

```bash
kubectl -n theharness get pods -o wide          # two harness pods, one auth, one console
```

**Health on both replicas.** Each pod answers on its own:

```bash
for p in $(kubectl -n theharness get pods -l app.kubernetes.io/name=harness -o name); do
  kubectl -n theharness port-forward "$p" 8082:8082 & sleep 2
  curl -s localhost:8082/health; echo " <- $p"; kill %1
done
```

**A run, and its sandbox as a pod.** Sign up, then start a run and watch the pods:

```bash
TOKEN=$(curl -s -X POST localhost:8080/auth/signup -H 'content-type: application/json' \
  -d '{"email":"you@example.com","password":"local-proof-1"}' | jq -r .token)
curl -s -X POST localhost:8080/api/chat -H "authorization: Bearer $TOKEN" \
  -H 'content-type: application/json' -d '{"prompt":"write hello.txt with the word hi"}'
kubectl -n theharness get pods -l app=theharness -w      # a theharness-<run>-<hash> pod appears and goes
```

**A second turn reads the first turn's file.** Send the same conversation a second prompt asking it to
read `hello.txt`; the workspace lives on the claim, so it is still there, in a fresh sandbox pod.

**The same run, watched from the other replica.** `GET /runs/{id}/events` on one pod, a run started
through the other: the trace streams because the event bus is bridged through Redis, not because the
two requests landed on the same JVM.

**The cap is global, not per pod.** With `MAX_CONCURRENT_RUNS=4` and two replicas, five simultaneous
runs across both pods are four accepted and one rejected with `429` and `Retry-After`. Per replica it
would be eight.

**A run that loses its replica.** Delete the pod running a run: the lease expires, the other replica
picks the run up and resumes it from the last checkpoint, without repeating a completed tool call.

## Tear it down

```bash
kind delete cluster --name theharness
```

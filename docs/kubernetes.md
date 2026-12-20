# Kubernetes

`deploy/` carries a second way to run the same services, on EKS and on kind, next to the one-box setup.
`deploy/eks/README.md` is the operator's document for it: the cluster, the box it was built beside, and the
day-to-day commands.

- `deploy/eks/cluster.yaml` is the eksctl cluster spec: cluster `theharness` in `ap-south-1`, a VPC with no NAT gateway and nodes in public subnets, one managed node group of two `t3.large`, the EBS CSI driver, and a Pod Identity role that lets the collector write to X-Ray.
- `deploy/eks/storageclass.yaml` is the default encrypted `gp3` class.
- `deploy/helm/theharness` is the chart for the services: the harness (`harness.replicas`, default 1), two auth pods, an optional console, a ServiceMonitor that scrapes `/metrics` every 15s, and the Grafana dashboard. Which sandbox backend it installs is `sandbox.backend`:
  - `docker` (default): one harness pod with a privileged `dind` sidecar, in which the sandboxes run. The harness reaches that daemon through a Unix socket inside the pod, and the sandbox bind mounts name paths in the sidecar's view of the volume. This is the box shape.
  - `kubernetes`: one pod per run, created and exec'd through the API. No daemon, no privileged container, no socket; the cluster schedules the sandbox. The chart then also installs a ServiceAccount with a Role scoped to the namespace (pods, pods/exec, pods/log, pods/status), a default-deny NetworkPolicy for sandbox pods, and the claim they mount at `/workspace`. `SANDBOX_PVC_MOUNT` is where the harness has the same claim, so a workspace path here is a `subPath` there. A sandbox pod is pinned to the harness pod's node, because a ReadWriteOnce claim is only mountable from one node; across nodes, use a ReadWriteMany claim or one claim per pod with the S3 snapshots as the shared truth, since a replica hydrates a workspace at the start of a turn.
- `deploy/kind/` is the free path: one kind cluster on one machine, two harness replicas, Postgres and Redis in the cluster, and the console on a NodePort. `deploy/kind/up.sh` builds the images, loads them into the node and installs the chart; `deploy/kind/README.md` lists what to check, including the checks that only pass if the distributed code is right (a run started on one replica and streamed from the other, a cap that is global rather than per pod, a run that resumes on the other replica).
- `deploy/helm/observability/*.yaml` are values files for kube-prometheus-stack, Tempo and the OpenTelemetry collector.
- `deploy/eks/trace-probe.yaml` is a Job that calls `GET /runs` three times with a token signed for a session that does not exist, so the harness asks auth to validate it and auth answers `401`: three traces that span both services.

## The console in a cluster

The chart carries an optional console: `console.enabled` is `false` by default, and when it is on, the
chart runs the `web/Dockerfile` image behind nginx, which proxies `/api` to the harness and `/auth` to
the auth service, on a ClusterIP or NodePort service. The harness image itself still ships no web
assets (`.dockerignore` excludes `web/`), and on the one-box path the console is served by
`deploy/nginx/` instead. The EKS measurement turned the chart's console on at NodePort 30080 and drove
it in a browser: that is check 8 in [eks-measured-2026-12-20.md](eks-measured-2026-12-20.md).

## Images and secrets

The images come from `deploy/eks/box-build.sh`, which exports the committed tree with `git archive` so no `.env` or untracked file reaches the image, and pushes `theharness/app` and `theharness/auth` to ECR tagged with the short commit. Both Dockerfiles are in that tree at the paths they build from (`Dockerfile`, `authentication/Dockerfile`), so nothing has to be renamed first; a directory given as its argument replaces the two root files. `deploy/eks/box-secret.sh` copies the box's `/srv/theharness/.env` into the `theharness-env` secret the chart reads.

The observability release reads an existing `grafana-admin` secret and never creates one, so Grafana will not start without it: `deploy/eks/grafana-secret.sh` makes that secret, with a random password, and the `observability` namespace it lives in. `deploy/eks/box-secret.sh` makes the `theharness` namespace the same way.

## An in-cluster Postgres needs `?sslmode=disable`

`DATABASE_URI` is read as a `postgres://` URL, and for any host that is not `localhost` or `127.0.0.1`
the harness asks the driver for TLS (`sslmode=require`), because that is what a managed database wants.
The test fixture in `deploy/eks/stack.yaml` is a plain `postgres:17-alpine` pod with no TLS, so a URL
pointed at it fails at startup with `The server does not support SSL`. Append `?sslmode=disable`:

```
DATABASE_URI=postgres://theharness:theharness@postgres.theharness.svc.cluster.local:5432/theharness?sslmode=disable
```

A managed Postgres (RDS, Supabase) keeps TLS and needs no change.

## The database needs `pgcrypto`

The auth service creates its own schema on first start, and the schema's first statement is
`CREATE EXTENSION IF NOT EXISTS pgcrypto`. A server without contrib modules (a source build, a slim
package) fails that statement and the auth pod exits instead of coming up empty. `postgres:17-alpine`
and every managed option include it; where it is missing, install `postgresql-contrib` on the server,
or run `CREATE EXTENSION IF NOT EXISTS pgcrypto;` against the database once.

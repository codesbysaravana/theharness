# theharness on EKS

Cluster `theharness` in ap-south-1 (account 021461613547): two t3.large nodes, Kubernetes 1.37.
The EC2 box `theharness-sec` keeps serving production; EKS runs the same build side by side and shares
the same Supabase database and Upstash Redis, so an account works on both.

```
namespace theharness                       namespace observability
  harness  (1 pod: harness + dind sidecar)   otel-collector  --> Tempo  (Grafana traces, 72h)
     |  GET /validate                          ^             --> AWS X-Ray
  auth     (2 pods)                            |  OTLP from the Java agent in every pod
                                             Prometheus (3d) <-- ServiceMonitors, Tempo span metrics
                                             Grafana          <-- Prometheus + Tempo
```

| Path | What it is |
|---|---|
| `Dockerfile`, `authentication/Dockerfile` | Service images, OpenTelemetry Java agent baked in at `/otel` |
| `deploy/eks/cluster.yaml` | eksctl cluster: VPC, node group, EBS CSI, Pod Identity for X-Ray |
| `deploy/eks/storageclass.yaml` | Default encrypted gp3 storage class |
| `deploy/eks/box-build.sh` | Runs on the box: builds both images from the committed tree, pushes to ECR |
| `deploy/eks/box-secret.sh` | Runs on the box: copies `/srv/theharness/.env` into the `theharness-env` secret |
| `deploy/eks/grafana-secret.sh` | Runs on the box: creates the `observability` namespace and the `grafana-admin` secret kube-prometheus-stack reads |
| `deploy/eks/trace-probe.yaml` | Job that makes three harness -> auth calls to prove tracing |
| `deploy/helm/theharness` | Chart for harness + auth, ServiceMonitor, Grafana dashboard |
| `deploy/helm/observability/*.yaml` | Values for kube-prometheus-stack, Tempo, OpenTelemetry collector |

## First install

On a fresh cluster, in this order. Both scripts run on the box (over SSM); the helm commands run from the
laptop, in the shell the next section sets up. Between them the two scripts make the namespaces the charts
install into.

1. `sudo bash box-secret.sh` creates the `theharness` namespace and the `theharness-env` secret from
   `/srv/theharness/.env`.
2. `sudo bash grafana-secret.sh` creates the `observability` namespace and the `grafana-admin` secret: user
   `admin`, a random password, read back with the command under Everyday use. Rerunning it keeps the
   password that is already there, so it cannot lock you out of a running Grafana.
3. The three observability releases, from the command at the top of each file in
   `deploy/helm/observability/`. `kube-prometheus-stack` needs `grafana-admin` from step 2, and fails to
   start Grafana without it.
4. `helm upgrade --install theharness deploy/helm/theharness -n theharness --set image.tag=<sha>`, once the
   images are in ECR (Ship a new version below).

## Shell setup (PowerShell, from the repo root)

```powershell
$t = "$PWD\tracer\.tools"
$env:Path = "$t\bin;$t\awscli\Amazon\AWSCLIV2;" + $env:Path
$env:AWS_CONFIG_FILE = "$t\aws-config"; $env:AWS_CA_BUNDLE = "$t\windows-roots.pem"
$env:KUBECONFIG = "$t\kubeconfig"
$env:HELM_CONFIG_HOME = "$t\helm\config"; $env:HELM_CACHE_HOME = "$t\helm\cache"; $env:HELM_DATA_HOME = "$t\helm\data"
aws login            # when kubectl says the token expired
kubectl get pods -A
```

## Everyday use

Look at it:

```powershell
kubectl -n theharness get pods
kubectl -n theharness logs deploy/harness -c harness -f
kubectl -n theharness logs deploy/auth -f
kubectl -n theharness port-forward svc/harness 8082:8082     # http://localhost:8082/health
```

Grafana (dashboard "theharness", Explore > Tempo for traces, Explore > Tempo > Service Graph):

```powershell
kubectl -n observability get secret grafana-admin -o jsonpath='{.data.admin-password}' |
  % { [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($_)) }   # user: admin
kubectl -n observability port-forward svc/kube-prometheus-stack-grafana 3000:80   # http://localhost:3000
```

Prometheus: `kubectl -n observability port-forward svc/kube-prometheus-stack-prometheus 9090:9090`.

X-Ray: CloudWatch console > X-Ray traces > Trace map, region ap-south-1. EKS spans carry
`deployment.environment=eks`, the box's carry `prod`.

Prove tracing end to end:

```powershell
kubectl -n theharness delete job trace-probe --ignore-not-found
kubectl -n theharness apply -f deploy/eks/trace-probe.yaml
kubectl -n theharness logs -f job/trace-probe        # three "GET /runs -> 401"
```

## Ship a new version

1. Push the commit to GitHub and `git pull` on the box, or let the existing box deploy do it.
2. Build and push the images on the box (via SSM), tagged with the short commit:
   `sudo bash box-build.sh`. It builds both images out of the committed tree, so there is nothing to
   stage first; pass a directory holding a `Dockerfile` and `.dockerignore` only to use those two in
   place of the committed ones.
3. Roll out: `helm upgrade theharness deploy/helm/theharness -n theharness --set image.tag=<sha>`.
4. Roll back: `helm rollback theharness -n theharness` (or `--set image.tag=<previous sha>`).

A changed secret in `/srv/theharness/.env`: rerun `box-secret.sh` on the box, then
`kubectl -n theharness rollout restart deploy/auth deploy/harness`.

## Sandbox backend

The chart installs the Docker sandbox backend by default: one harness pod with a privileged `dind`
sidecar, sandboxes as containers inside it. To run sandboxes as pods instead:

```
helm upgrade theharness deploy/helm/theharness -n theharness \
  --set image.tag=<sha> \
  --set sandbox.backend=kubernetes \
  --set sandbox.image=$REG/theharness/sandbox:<sha> \
  --set harness.replicas=2
```

That also installs the ServiceAccount, Role (pods, pods/exec, pods/log, pods/status), RoleBinding and
the default-deny NetworkPolicy. `box-build.sh` builds and pushes the sandbox image along with the two
services, so the cluster pulls it from ECR. Two replicas on a ReadWriteOnce claim have to sit on the
same node, which is what the single node group gives you; the sandbox pod is pinned to the harness
pod's node for the same reason. For a harness pod per node, give each replica its own claim and let
the S3 snapshots be the shared truth.

## Notes

- The harness pod is a single replica on a ReadWriteOnce EBS volume (`harness-data`, kept even if the
  chart is uninstalled). It holds conversations, workspaces, the clone cache and the dind image store.
- Sandboxes run in the privileged `dind` sidecar, reached only through a Unix socket shared inside the
  pod. The first start builds the sandbox image there (about 100 s); later starts reuse it.
- Nothing is exposed to the internet: everything is reached with `kubectl port-forward`. Exposing the
  harness needs a LoadBalancer or the AWS Load Balancer Controller plus a TLS certificate.
- Cost while running: about $215 a month (control plane $73, two t3.large about $130, EBS and public
  IPs the rest). Scale down: `eksctl scale nodegroup --cluster theharness --name main --nodes 1`.
  Remove everything: `eksctl delete cluster -f deploy/eks/cluster.yaml` (then delete the ECR repos
  `theharness/app` and `theharness/auth`).

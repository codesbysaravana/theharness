#!/usr/bin/env bash
# The whole local proof on one machine, with no managed Kubernetes and no cloud account:
#
#   deploy/kind/up.sh
#
# It makes a kind cluster, builds the four images from this tree, loads them into the node, starts
# Postgres and Redis, creates the secret the chart reads, installs the chart with two harness
# replicas, and waits for both to be Ready. Everything stays on the box; `kind delete cluster` removes
# all of it.
#
# Requires: docker, kind, kubectl, helm.
set -euo pipefail

cd "$(dirname "$0")/../.."
NAMESPACE=theharness
CLUSTER=theharness
TAG=dev

echo "== cluster"
if ! kind get clusters | grep -qx "$CLUSTER"; then
  kind create cluster --config deploy/kind/kind-cluster.yaml
fi

echo "== images"
docker build -q -t "theharness/app:$TAG" .
docker build -q -t "theharness/auth:$TAG" authentication/
docker build -q -t "theharness/sandbox:$TAG" sandbox/
docker build -q -t "theharness/web:$TAG" web/
for image in app auth sandbox web; do
  kind load docker-image "theharness/$image:$TAG" --name "$CLUSTER"
done

echo "== namespace, database, queue"
kubectl create namespace "$NAMESPACE" --dry-run=client -o yaml | kubectl apply -f -
kubectl -n "$NAMESPACE" apply -f deploy/kind/stack.yaml
kubectl -n "$NAMESPACE" rollout status deploy/postgres --timeout=180s
kubectl -n "$NAMESPACE" rollout status deploy/redis --timeout=120s

# One secret for both services, the same keys the box's .env carries. The model provider defaults to
# the stub so a run costs nothing and behaves the same every time; pass a real key to change that.
JWT_SECRET=${JWT_SECRET:-$(head -c 32 /dev/urandom | base64 | tr -d '\n=' | tr '+/' '-_')}
kubectl -n "$NAMESPACE" create secret generic theharness-env \
  --from-literal=JWT_SECRET="$JWT_SECRET" \
  --from-literal=DATABASE_URI="postgres://theharness:theharness@postgres:5432/theharness?sslmode=disable" \
  --from-literal=REDIS_URI="redis://redis:6379" \
  --from-literal=RUN_STORE=postgres \
  --from-literal=RUN_LEASE_STORE=redis \
  --from-literal=RUN_ADMISSION_STORE=redis \
  --from-literal=CONVERSATION_STORE=postgres \
  --from-literal=MODEL_PROVIDER="${MODEL_PROVIDER:-stub}" \
  --from-literal=OPENAI_API_KEY="${OPENAI_API_KEY:-}" \
  --from-literal=MAX_CONCURRENT_RUNS="${MAX_CONCURRENT_RUNS:-4}" \
  --dry-run=client -o yaml | kubectl apply -f -

echo "== chart"
helm upgrade --install theharness deploy/helm/theharness -n "$NAMESPACE" \
  -f deploy/kind/values.yaml --set image.tag="$TAG"
kubectl -n "$NAMESPACE" rollout status deploy/harness --timeout=300s
kubectl -n "$NAMESPACE" rollout status deploy/auth --timeout=180s
kubectl -n "$NAMESPACE" rollout status deploy/console --timeout=120s

echo
kubectl -n "$NAMESPACE" get pods -o wide
echo
echo "console: http://localhost:8080   (NodePort 30080 published by kind)"
echo "health:  kubectl -n $NAMESPACE port-forward svc/harness 8082:8082"

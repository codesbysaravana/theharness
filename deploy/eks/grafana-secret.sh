#!/usr/bin/env bash
# Runs on the box: creates the grafana-admin secret that deploy/helm/observability/kube-prometheus-stack.yaml
# reads (admin.existingSecret, keys admin-user and admin-password), and the observability namespace the
# three observability releases install into. The chart is configured to read an existing secret and never
# makes one, so this has to run before that release is installed or Grafana stays in CreateContainerConfigError.
# A secret that already exists is left alone, so rerunning this never changes the password of a live Grafana.
set -euo pipefail
NS=observability
export KUBECONFIG=/root/.kube/theharness
umask 077
tmp=$(mktemp)
trap 'shred -u "$tmp" 2>/dev/null || rm -f "$tmp"' EXIT

aws eks update-kubeconfig --region ap-south-1 --name theharness >/dev/null

kubectl get namespace "$NS" >/dev/null 2>&1 || kubectl create namespace "$NS"

if kubectl -n "$NS" get secret grafana-admin >/dev/null 2>&1; then
  echo "secret $NS/grafana-admin already exists, left as it is"
  exit 0
fi

# 24 random bytes in base64 are 32 characters with no padding; dropping +, / and = leaves 20 to 32
# letters and digits, which survives a shell, a URL and a YAML string unchanged.
pw=$(head -c 24 /dev/urandom | base64 | tr -d '\n=+/')
printf 'admin-user=admin\nadmin-password=%s\n' "$pw" > "$tmp"
kubectl -n "$NS" create secret generic grafana-admin --from-env-file="$tmp" \
  --dry-run=client -o yaml | kubectl apply -f -
echo "secret $NS/grafana-admin created, user admin, password in the secret"

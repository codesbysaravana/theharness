#!/usr/bin/env bash
# Runs on the box: copies the services' environment into the theharness-env secret on EKS. The values
# are read the way the systemd services read them (bash `source`, so quoting is handled), go to a
# private temp file, and never leave the box except to the cluster.
set -euo pipefail
ENV_FILE=/srv/theharness/.env
export KUBECONFIG=/root/.kube/theharness
umask 077
tmp=$(mktemp)
trap 'shred -u "$tmp" 2>/dev/null || rm -f "$tmp"' EXIT
(
  set -a; . "$ENV_FILE"; set +a
  for k in $(grep -oE '^[A-Za-z_][A-Za-z0-9_]*=' "$ENV_FILE" | tr -d =); do
    printf '%s=%s\n' "$k" "${!k}"
  done
) > "$tmp"
aws eks update-kubeconfig --region ap-south-1 --name theharness >/dev/null
kubectl get namespace theharness >/dev/null 2>&1 || kubectl create namespace theharness
kubectl -n theharness create secret generic theharness-env --from-env-file="$tmp" \
  --dry-run=client -o yaml | kubectl apply -f -
echo "secret theharness-env holds $(wc -l < "$tmp") keys"

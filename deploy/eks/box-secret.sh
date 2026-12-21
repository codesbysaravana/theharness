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

# The in-cluster Postgres password is generated here, once, and kept in the cluster: the repository
# never carries a working database credential. Re-running keeps the existing one, so a redeploy does
# not lock the database away from a running harness.
if ! kubectl -n theharness get secret theharness-pg >/dev/null 2>&1; then
  pg_pw=$(head -c 24 /dev/urandom | base64 | tr -d '/+=' | head -c 32)
  kubectl -n theharness create secret generic theharness-pg --from-literal=password="$pg_pw"
  echo "created secret theharness-pg with a generated password"
  if ! grep -q '^DATABASE_URI=' "$ENV_FILE"; then
    echo "DATABASE_URI is not in $ENV_FILE: add"
    echo "  DATABASE_URI=postgres://theharness:$pg_pw@postgres.theharness.svc.cluster.local:5432/theharness"
    echo "then run this script again so the harness reads it."
  fi
else
  echo "secret theharness-pg already exists; keeping its password"
fi

#!/usr/bin/env bash
# Failover drill: runs in flight, one harness replica deleted, watch the lease expire and the
# other replicas reclaim. Everything printed is a command's own output.
set -uo pipefail
source /downloads/aws/env.sh
export KUBECONFIG=/home/sandbox/.kube/config
NS=theharness
PG="kubectl -n $NS exec -i deploy/postgres -- psql -U theharness -d theharness -At"

echo "== harness replicas before"
kubectl -n $NS get pods -l app.kubernetes.io/name=harness -o custom-columns='NAME:.metadata.name,NODE:.spec.nodeName,STATUS:.status.phase'

kubectl -n $NS port-forward svc/auth 8081:8081 >/tmp/pf1.log 2>&1 &
kubectl -n $NS port-forward svc/harness 8082:8082 >/tmp/pf2.log 2>&1 &
sleep 4

echo "== launching 60 real runs"
python3 /downloads/aws/loadgen.py --n 60 --out /downloads/aws/load-drill.jsonl --timeout 240 \
  --prompt "Use the run_command tool three times: print the date, then list /workspace, then print the hostname. Then reply with one short sentence." > /tmp/loadgen-drill.log 2>&1 &
LG=$!
sleep 12

echo "== leases by owner instance (Redis is the lease store: RUN_LEASE_STORE=redis)"
LEASES=$(kubectl -n $NS exec -i deploy/redis -- sh -c 'for k in $(redis-cli --scan --pattern "agenthandler:lease:*"); do echo "${k##*:} $(redis-cli get $k)"; done' 2>/dev/null)
echo "$LEASES" | awk 'NF==2 {print $2}' | sed 's/:.*$//' | sort | uniq -c | sort -rn | head -5
VICTIM=$(echo "$LEASES" | awk 'NF==2 {print $2}' | sed 's/:.*$//' | sort | uniq -c | sort -rn | head -1 | awk '{print $2}')
OWNED_RUNS=$(echo "$LEASES" | awk -v v="$VICTIM:" 'NF==2 && index($2, v)==1 {print $1}')
echo "victim=$VICTIM"
echo "runs it held: $(echo $OWNED_RUNS | wc -w)"

echo "== deleting $VICTIM at $(date -u +%H:%M:%S)"
kubectl -n $NS delete pod "$VICTIM" --grace-period=0 --force 2>&1 | tail -1

for i in $(seq 1 10); do
  sleep 6
  n=$($PG -c "select count(*) from runs where status='INTERRUPTED';" 2>/dev/null)
  echo "  t+$((i*6))s interrupted_total=$n"
  [ "${n:-0}" -ge 1 ] && break
done

echo "== the runs that replica held, after the reclaim"
for r in $OWNED_RUNS; do $PG -c "select run_id, status, coalesce(error,'') from runs where run_id='$r';" 2>&1; done | head -20
echo "== fence epoch per affected run (Redis)"
for r in $OWNED_RUNS; do echo "  $r epoch=$($RD get agenthandler:fence:$r)"; done | head -10
echo "== reclaim log lines from the surviving replicas"
kubectl -n $NS logs -l app.kubernetes.io/name=harness --tail=200 2>&1 | grep -i 'reclaim' | tail -5
wait $LG 2>/dev/null
echo "== drill batch finished: $(date -u +%H:%M:%S)"
python3 /downloads/aws/stats.py /downloads/aws/load-drill.jsonl 2>&1 | head -8
kill %1 %2 2>/dev/null
true

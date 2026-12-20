# Trace dashboard for one box

```bash
sudo bash deploy/box/observability/install.sh
```

Installs Tempo, Prometheus and Grafana under `/opt/observability`, writes their config into
`/etc/observability` and `/etc/grafana`, starts them as systemd units, and publishes Grafana at
`https://<harness host>/grafana/` through the existing nginx behind basic auth.

- Tempo: `127.0.0.1:3200` query, `127.0.0.1:14317` OTLP in, 72 h of traces, span metrics to Prometheus.
- Prometheus: `127.0.0.1:9090`, remote-write receiver on, 15 days of span metrics.
- Grafana: `127.0.0.1:3000`, anonymous **Viewer** inside the box, `serve_from_sub_path`, dashboard
  provisioned from `grafana/grafana-dashboard.json`.
- The gate: nginx `location /grafana/` with basic auth, user `harness`, password in
  `/root/observability.env`. The location also drops the site-wide CSP for that path only, because Grafana
  cannot run under it.
- The collector the app already talks to is rewritten from `collector.yaml`, adding the Tempo exporter
  next to the existing X-Ray one, and restarted.

Nothing in this directory is reachable from the internet without that password. `install.sh` is
idempotent: rerun it after a version bump and the data directories and the password are kept.

## Checking it without the browser

```bash
curl -s 'http://127.0.0.1:3200/api/search' --data-urlencode 'q={ name = "run" }' | head
curl -s 'http://127.0.0.1:9090/api/v1/query' --data-urlencode 'query=sum by (span_name) (traces_spanmetrics_latency_count)' | head
```

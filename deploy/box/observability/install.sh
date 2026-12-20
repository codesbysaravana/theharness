#!/bin/bash
# The trace dashboard for one harness box, installed the same way every time:
#   sudo bash deploy/box/observability/install.sh
#
# What it does, in order:
#   1. Tempo, Prometheus and Grafana as plain binaries under /opt/observability (no container
#      runtime needed, no images to pull, nothing to rebuild).
#   2. Tempo on 127.0.0.1:3200 (query) and 127.0.0.1:14317 (OTLP in), Prometheus on 127.0.0.1:9090,
#      Grafana on 127.0.0.1:3000. None of the three is reachable from the internet by itself.
#   3. Grafana published at https://<harness host>/grafana/ through the nginx that already fronts
#      the harness, behind basic auth with a generated password in /root/observability.env.
#   4. The dashboard in this directory provisioned into Grafana, read-only from the UI.
#
# It is idempotent: run it again after a version bump and it replaces the binaries, keeps the data
# directories, and keeps the existing password.
set -euo pipefail

TEMPO_VERSION=2.7.1
PROMETHEUS_VERSION=3.1.0
GRAFANA_VERSION=11.4.0

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OPT=/opt/observability
CONF=/etc/observability
GRAFANA_HOME=$OPT/grafana
CREDS=/root/observability.env
HTPASSWD=/etc/nginx/.htpasswd-observability
# sites-enabled holds symlinks, and grep -r does not follow those, so -R and a tolerant exit.
SITE=$(grep -Rl 'server_name harness\.' /etc/nginx/sites-enabled/ 2>/dev/null | head -1 || true)

log() { echo "[observability] $*"; }

install_binaries() {
  mkdir -p "$OPT"
  if [ ! -x "$OPT/tempo/tempo" ] || ! "$OPT/tempo/tempo" -version 2>/dev/null | grep -q "$TEMPO_VERSION"; then
    log "installing Tempo $TEMPO_VERSION"
    curl -fsSL -o /tmp/tempo.tgz \
      "https://github.com/grafana/tempo/releases/download/v$TEMPO_VERSION/tempo_${TEMPO_VERSION}_linux_amd64.tar.gz"
    rm -rf "$OPT/tempo" && mkdir -p "$OPT/tempo"
    tar xzf /tmp/tempo.tgz -C "$OPT/tempo"
  fi
  if [ ! -x "$OPT/prometheus/prometheus" ]; then
    log "installing Prometheus $PROMETHEUS_VERSION"
    curl -fsSL -o /tmp/prometheus.tgz \
      "https://github.com/prometheus/prometheus/releases/download/v$PROMETHEUS_VERSION/prometheus-${PROMETHEUS_VERSION}.linux-amd64.tar.gz"
    rm -rf "$OPT/prometheus" && mkdir -p "$OPT/prometheus"
    tar xzf /tmp/prometheus.tgz -C "$OPT/prometheus" --strip-components=1
  fi
  if [ ! -x "$GRAFANA_HOME/bin/grafana" ]; then
    log "installing Grafana $GRAFANA_VERSION"
    curl -fsSL -o /tmp/grafana.tgz "https://dl.grafana.com/oss/release/grafana-${GRAFANA_VERSION}.linux-amd64.tar.gz"
    rm -rf "$GRAFANA_HOME" && mkdir -p "$GRAFANA_HOME"
    tar xzf /tmp/grafana.tgz -C "$GRAFANA_HOME" --strip-components=1
  fi
}

install_config() {
  log "config in $CONF"
  mkdir -p "$CONF" /etc/grafana/provisioning/datasources /etc/grafana/provisioning/dashboards /etc/grafana/dashboards
  install -m 644 "$HERE/tempo.yaml" "$CONF/tempo.yaml"
  install -m 644 "$HERE/prometheus.yml" "$CONF/prometheus.yml"
  install -m 644 "$HERE/grafana-datasources.yaml" /etc/grafana/provisioning/datasources/datasources.yaml
  install -m 644 "$HERE/grafana-dashboards.yaml" /etc/grafana/provisioning/dashboards/dashboards.yaml
  install -m 644 "$HERE/grafana/grafana-dashboard.json" /etc/grafana/dashboards/theharness-run-timings.json
  # The collector the app already talks to: same file it was started with, plus the Tempo exporter.
  mkdir -p /srv/theharness/otel
  install -m 644 "$HERE/collector.yaml" /srv/theharness/otel/collector.yaml
  mkdir -p /var/lib/tempo/blocks /var/lib/tempo/wal /var/lib/tempo/generator/wal /var/lib/tempo/generator/traces
  mkdir -p /var/lib/prometheus /var/lib/grafana /var/log/grafana
}

install_units() {
  log "systemd units"
  cat > /etc/systemd/system/tempo.service <<UNIT
[Unit]
Description=Tempo (traces for theharness)
After=network-online.target
[Service]
ExecStart=$OPT/tempo/tempo -config.file=$CONF/tempo.yaml
Restart=always
RestartSec=3
User=root
[Install]
WantedBy=multi-user.target
UNIT

  cat > /etc/systemd/system/prometheus.service <<UNIT
[Unit]
Description=Prometheus (span metrics for theharness)
After=network-online.target
[Service]
ExecStart=$OPT/prometheus/prometheus \\
  --config.file=$CONF/prometheus.yml \\
  --storage.tsdb.path=/var/lib/prometheus \\
  --web.listen-address=127.0.0.1:9090 \\
  --web.enable-remote-write-receiver \\
  --storage.tsdb.retention.time=15d
Restart=always
RestartSec=3
User=root
[Install]
WantedBy=multi-user.target
UNIT

  cat > /etc/systemd/system/grafana.service <<UNIT
[Unit]
Description=Grafana (theharness trace dashboard)
After=network-online.target tempo.service prometheus.service
[Service]
Environment=GF_PATHS_DATA=/var/lib/grafana
Environment=GF_PATHS_LOGS=/var/log/grafana
Environment=GF_PATHS_PLUGINS=/var/lib/grafana/plugins
Environment=GF_PATHS_PROVISIONING=/etc/grafana/provisioning
Environment=GF_SERVER_HTTP_ADDR=127.0.0.1
Environment=GF_SERVER_HTTP_PORT=3000
Environment=GF_SERVER_DOMAIN=harness.microps.in
Environment=GF_SERVER_ROOT_URL=%(protocol)s://%(domain)s/grafana/
Environment=GF_SERVER_SERVE_FROM_SUB_PATH=true
Environment=GF_AUTH_ANONYMOUS_ENABLED=true
Environment=GF_AUTH_ANONYMOUS_ORG_ROLE=Viewer
Environment=GF_AUTH_BASIC_ENABLED=false
Environment=GF_AUTH_DISABLE_LOGIN_FORM=true
Environment=GF_ANALYTICS_REPORTING_ENABLED=false
Environment=GF_ANALYTICS_CHECK_FOR_UPDATES=false
Environment=GF_ANALYTICS_CHECK_FOR_PLUGIN_UPDATES=false
ExecStart=$GRAFANA_HOME/bin/grafana server --homepath $GRAFANA_HOME --config $GRAFANA_HOME/conf/defaults.ini
Restart=always
RestartSec=3
User=root
[Install]
WantedBy=multi-user.target
UNIT

  systemctl daemon-reload
  systemctl enable --now tempo prometheus grafana
  # The collector mounts this file, so it has to be restarted to pick up the Tempo exporter.
  if docker ps --format '{{.Names}}' | grep -qx theharness-otel; then
    docker restart theharness-otel >/dev/null
  fi
}

install_gate() {
  log "nginx gate"
  if [ ! -f "$CREDS" ]; then
    PASS=$(openssl rand -base64 24 | tr -d '/+=' | head -c 24)
    printf 'OBSERVABILITY_USER=harness\nOBSERVABILITY_PASSWORD=%s\n' "$PASS" > "$CREDS"
    chmod 600 "$CREDS"
  fi
  . "$CREDS"
  printf '%s:%s\n' "$OBSERVABILITY_USER" "$(openssl passwd -apr1 "$OBSERVABILITY_PASSWORD")" > "$HTPASSWD"
  chmod 640 "$HTPASSWD"
  chgrp www-data "$HTPASSWD"

  cat > /etc/nginx/snippets/theharness-observability.conf <<'SNIP'
# The trace dashboard. Grafana itself listens on 127.0.0.1:3000; this is the only way in, and it
# needs the basic-auth password from /root/observability.env.
# The add_header line is load bearing: it drops the site's Content-Security-Policy for this
# location only, which Grafana cannot run under, and keeps nosniff.
location /grafana/ {
    limit_req zone=th_site burst=200 nodelay;
    auth_basic "theharness observability";
    auth_basic_user_file /etc/nginx/.htpasswd-observability;
    add_header X-Content-Type-Options nosniff always;
    proxy_pass http://127.0.0.1:3000;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_read_timeout 120s;
}
SNIP

  if [ -n "$SITE" ] && ! grep -q 'theharness-observability.conf' "$SITE"; then
    # Outside sites-enabled: nginx loads every file in there, and a second default_server is a
    # configuration error rather than a backup.
    cp "$SITE" "/root/theharness-nginx.bak-$(date +%s)"
    python3 - "$SITE" <<'PY'
import sys
path = sys.argv[1]
text = open(path).read()
marker = "    location /api/ {"
include = "    include /etc/nginx/snippets/theharness-observability.conf;\n\n"
if include in text:
    sys.exit(0)
if marker not in text:
    raise SystemExit("could not find the /api/ location to insert before")
open(path, "w").write(text.replace(marker, include + marker, 1))
PY
  fi
  nginx -t
  systemctl reload nginx
}

install_binaries
install_config
install_units
install_gate

. "$CREDS"
log "done"
log "dashboard: https://harness.microps.in/grafana/d/theharness-run-timings"
log "basic auth user: $OBSERVABILITY_USER (password in $CREDS)"
log "tempo/prometheus/grafana listen on 127.0.0.1 only"

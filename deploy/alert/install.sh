#!/usr/bin/env bash
# Puts the health check on the box: the script, the unit, the timer, and the timer switched on.
# Run it as root from this directory, once. It changes nothing else.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

install -m 0755 "${here}/theharness-health-check.sh" /usr/local/bin/theharness-health-check
install -m 0644 "${here}/theharness-alert.service" /etc/systemd/system/theharness-alert.service
install -m 0644 "${here}/theharness-alert.timer" /etc/systemd/system/theharness-alert.timer
install -d -m 0755 /var/lib/theharness-alert

if [ ! -f /etc/theharness-alert.env ]; then
    install -m 0644 "${here}/theharness-alert.env.example" /etc/theharness-alert.env
    echo "wrote /etc/theharness-alert.env (all defaults; edit it to set a webhook)"
fi

systemctl daemon-reload
systemctl enable --now theharness-alert.timer

echo
systemctl list-timers theharness-alert.timer --no-pager || true
echo
echo "check it now with: systemctl start theharness-alert.service; journalctl -t theharness-alert -n 5"

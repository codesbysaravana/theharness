#!/usr/bin/env bash
#
# One health check for theharness. Run it by hand or let theharness-alert.timer run it every minute.
#
#   exit 0  /health answered 200 with {"status":"ok",...}
#   exit 1  it did not, and the failure has been reported (or was already reported recently)
#
# What "reported" means, in order: a line in the journal (always), a broadcast to anyone logged in on
# the box (always, when there is a session), and a POST to $HARNESS_ALERT_WEBHOOK when one is set.
# Nothing here needs a paid service: journald, wall and curl are already on the box.
#
# Environment (all optional, set them in /etc/theharness-alert.env):
#   HARNESS_HEALTH_URL              default http://127.0.0.1:8082/health
#                                   use https://127.0.0.1/api/health with HARNESS_HEALTH_INSECURE=1 to
#                                   check the whole path through nginx instead of the harness alone
#   HARNESS_HEALTH_TIMEOUT_SECONDS  default 5
#   HARNESS_HEALTH_INSECURE         default 0; 1 passes curl -k (the box's certificate is self-signed)
#   HARNESS_ALERT_WEBHOOK           default unset; the one value to set to get a push instead of a
#                                   journal line. A URL that takes {"text": "..."} as JSON: a Slack
#                                   incoming webhook, a Discord webhook, a Mattermost webhook
#   HARNESS_ALERT_WEBHOOK_CHAT_ID   default unset; only for a destination that also needs a chat id
#                                   (Telegram: https://api.telegram.org/bot<token>/sendMessage)
#   HARNESS_ALERT_STATE_DIR         default /var/lib/theharness-alert
#   HARNESS_ALERT_REPEAT_SECONDS    default 3600; how often a still-failing check repeats itself

set -uo pipefail

URL="${HARNESS_HEALTH_URL:-http://127.0.0.1:8082/health}"
TIMEOUT="${HARNESS_HEALTH_TIMEOUT_SECONDS:-5}"
STATE_DIR="${HARNESS_ALERT_STATE_DIR:-/var/lib/theharness-alert}"
REPEAT_SECONDS="${HARNESS_ALERT_REPEAT_SECONDS:-3600}"
WEBHOOK="${HARNESS_ALERT_WEBHOOK:-}"
CHAT_ID="${HARNESS_ALERT_WEBHOOK_CHAT_ID:-}"
STATE_FILE="${STATE_DIR}/down"

INSECURE=()
if [ "${HARNESS_HEALTH_INSECURE:-0}" = "1" ]; then
    INSECURE=(-k)
fi

mkdir -p "$STATE_DIR" 2>/dev/null || true

notify() {
    local kind="$1" message="$2"
    if [ "$kind" = "down" ]; then
        logger -t theharness-alert -p user.err "$message" 2>/dev/null || true
    else
        logger -t theharness-alert -p user.info "$message" 2>/dev/null || true
    fi
    if command -v wall >/dev/null 2>&1; then
        printf 'theharness: %s\n' "$message" | wall 2>/dev/null || true
    fi
    if [ -n "$WEBHOOK" ]; then
        local escaped payload
        escaped="$(printf '%s' "$message" | sed 's/\\/\\\\/g; s/"/\\"/g')"
        if [ -n "$CHAT_ID" ]; then
            payload="{\"chat_id\":\"${CHAT_ID}\",\"text\":\"${escaped}\"}"
        else
            payload="{\"text\":\"${escaped}\"}"
        fi
        curl -sS --max-time 5 -X POST -H 'Content-Type: application/json' \
            --data "$payload" "$WEBHOOK" >/dev/null 2>&1 || true
    fi
}

# One request, with the status code on the last line whatever happens: a refused connection prints
# 000, which is a failure like any other and keeps the reporting path the same.
raw="$(curl -sS "${INSECURE[@]}" --max-time "$TIMEOUT" -w '\n%{http_code}' "$URL" 2>&1)"
status_code="$(printf '%s' "$raw" | tail -n 1)"
body="$(printf '%s' "$raw" | sed '$d' | tr -d '\n' | cut -c1-200)"

healthy=0
if [ "$status_code" = "200" ] && printf '%s' "$body" | grep -Eq '"status"[[:space:]]*:[[:space:]]*"ok"'; then
    healthy=1
fi

now="$(date +%s)"

if [ "$healthy" = "1" ]; then
    if [ -f "$STATE_FILE" ]; then
        down_since="$(cut -d' ' -f1 "$STATE_FILE")"
        rm -f "$STATE_FILE"
        notify recovered "theharness /health is answering again at ${URL} (it was down since $(date -d "@${down_since}" 2>/dev/null || echo "$down_since"))"
    fi
    exit 0
fi

# Still down. Report the first failure, then once per HARNESS_ALERT_REPEAT_SECONDS rather than every
# minute: an alert nobody reads because it arrives sixty times an hour is not an alert.
if [ -f "$STATE_FILE" ]; then
    last_reported="$(cut -d' ' -f1 "$STATE_FILE")"
    if [ $((now - last_reported)) -lt "$REPEAT_SECONDS" ]; then
        exit 1
    fi
fi

printf '%s %s\n' "$now" "${status_code}" > "$STATE_FILE" 2>/dev/null || true
notify down "theharness /health failed at ${URL}: HTTP ${status_code:-no answer} ${body}"
exit 1

# Operations: metrics, alerts and the startup clock

What the process exports, what the one wired-up alert does, and how a run's startup is measured.

## Metrics and alerts

Everything below is exported by the process on `http://127.0.0.1:9091/metrics`, in Prometheus text
format. Names are Micrometer's, which is to say Prometheus' conventions: dots become underscores,
counters get `_total`, and every duration is exported in **seconds** as `<name>_seconds` with a
`_count` and a `_sum`.

| Metric | Type | Labels | Answers |
| :--- | :--- | :--- | :--- |
| `harness_runs_started_total` | counter | none | How many runs were admitted |
| `harness_runs_duration_seconds` | histogram | `outcome` = `completed`, `failed`, `cancelled`, `interrupted` | How long a run held a slot; its `_count` is how many ended each way |
| `harness_runs_active` | gauge | none | Runs holding a slot right now |
| `harness_runs_queue_depth` | gauge | none | Runs waiting for a slot right now |
| `harness_runs_admission_wait_seconds` | histogram | none | How long a run waited for its slot before starting |
| `harness_sandbox_startup_seconds` | histogram | none | Time from "this run needs a container" to "the container is ready", creation or wake-up included |
| `http_server_requests_seconds` | histogram | `method`, `route`, `status` | Every HTTP request. `route` is the **template** (`/runs/{id}`, `unmatched`), never the path as asked, so a run id can never become a label |

A few queries, one per question the table above is meant to answer:

```promql
sum(increase(harness_runs_started_total[1h]))                                  # runs started
sum by (outcome) (increase(harness_runs_duration_seconds_count[1h]))           # completed / failed / cancelled
histogram_quantile(0.95, sum by (le) (rate(harness_runs_duration_seconds_bucket[5m])))   # p95 run time
harness_runs_active                                                            # in flight
harness_runs_queue_depth                                                       # queue depth
histogram_quantile(0.95, sum by (le) (rate(harness_runs_admission_wait_seconds_bucket[5m])))
histogram_quantile(0.95, sum by (le) (rate(harness_sandbox_startup_seconds_bucket[5m])))
sum by (route, status) (rate(http_server_requests_seconds_count[5m]))          # request rate by route
histogram_quantile(0.95, sum by (le, route) (rate(http_server_requests_seconds_bucket[5m])))
```

Durations are recorded with `publishPercentiles(0.5, 0.95, 0.99)` as well as histogram buckets, so
both `harness_runs_duration_seconds{quantile="0.95"}` and `histogram_quantile` work. The buckets are
Micrometer's defaults, which are tuned for sub-second work; a run takes seconds to minutes, so the
`histogram_quantile` line is coarse for run duration and the `quantile` series is the honest one
there. Scrape it every 15s or 30s:

```yaml
scrape_configs:
  - job_name: theharness
    static_configs:
      - targets: ["127.0.0.1:9091"]
```

The endpoint binds loopback by default, so a Prometheus on the box reaches it and nothing else does.
It is not behind the API's bearer token, which is exactly why it does not share the API port.

### The one alert that is wired up

Metrics nobody looks at are decoration, so one alert is real: `deploy/alert/` holds a health check and
a systemd timer that runs it every minute.

```bash
sudo deploy/alert/install.sh          # on the box, once
systemctl start theharness-alert.service
journalctl -t theharness-alert -n 5
```

What it does: `curl` the URL in `HARNESS_HEALTH_URL` (default `http://127.0.0.1:8082/health`), and when
the answer is not `200 {"status":"ok"...}` write one line to the journal, broadcast it with `wall` to
anyone logged in, and POST `{"text": "..."}` to `HARNESS_ALERT_WEBHOOK` if that is set. A still-failing
check repeats once an hour rather than every minute, and the recovery is reported once.

Every setting lives in `/etc/theharness-alert.env`, written with defaults by the installer; the script
reads it and never needs editing. To turn the alert into a push, set one value, `HARNESS_ALERT_WEBHOOK`
on **line 16 of `/etc/theharness-alert.env`**, to a URL that accepts `{"text": "..."}`: a Slack incoming
webhook, a Discord or Mattermost webhook. Telegram wants a chat id too, so it also uses
`HARNESS_ALERT_WEBHOOK_CHAT_ID` on line 17, with the URL `https://api.telegram.org/bot<token>/sendMessage`.
Unset means journal and `wall` only, which is the state the installer leaves it in. Then
`sudo systemctl restart theharness-alert.timer` so the next check rereads the file.

Why this and not something else: the box already has systemd, curl and journald, and none of them cost
anything. It catches the failure that matters most on a single box, which is the harness not answering
at all; a Grafana panel or a paid uptime service would catch the same thing for money and one more
service to keep alive. The cost is that the check is local: if the whole box is down, nothing on it can
say so, and that is what a second pair of eyes outside the box is for.

## Startup

Startup is the gap between the run being admitted and its sandbox being ready for the first command.

- **Admitted** is the moment `POST /chat` takes a permit and writes the run record, before any model call. That is `admittedAt` on the run.
- **Sandbox ready** is the moment a container for that run is confirmed running and about to take its first `docker exec`. That is `sandboxReadyAt`.

A container is made on the first `run_command`, not at admission, so a run that never calls a tool has no startup figure at all, and what it does have is model latency rather than environment setup. Admission is stamped once, when the run first starts; a resumed run keeps the original admission.

`GET /runs/{id}` reports the timestamps and the gaps between them: `admitted_at`, `first_model_call_at`, `first_tool_call_at`, `sandbox_ready_at`, `startup_ms`, `time_to_first_model_call_ms`, `time_to_first_tool_call_ms`, `total_ms`. Every trace event also carries `ts`, epoch millis from the harness clock, so a run's timeline can be read off its own record without a log line.

`queue_wait_ms` appears on a run that had to wait in the run queue for a slot (see `MAX_QUEUED_RUNS`). It is not part of `startup_ms`: that clock starts when the run is admitted, which is when it gets its slot.

`sandbox_wait_ms` appears on a run that had to wait for a container slot (see `MAX_SANDBOX_CONTAINERS`), summed over its tool calls. A run that never waited does not carry it. A run that waited has a `startup_ms` that includes the wait.

Keep the two numbers apart: `startup_ms` is the environment, and `time_to_first_model_call_ms` is the model. Quoting one as the other is how a startup claim stops being true.


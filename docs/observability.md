# Observability

Two things exist, and they answer different questions.

**The run's own trace** (`runs/<runId>.json`, `runs/<runId>.events.jsonl`, `GET /runs/{id}/events`) is
what the console renders: every step, tool call, latency, token count and the final answer. It is the
harness's record and it works with nothing else running.

**OpenTelemetry traces** are the timeline as a tracing backend sees it. They exist so a run's time can be
split by *kind of work* across many runs, which the per-run record cannot answer: is a slow run waiting on
the model, on a container, or on the harness itself.

## What is instrumented

One trace per run. The spans, with the attributes that make them searchable:

| Span | Where it is made | Attributes |
| --- | --- | --- |
| `run` | `LLMService.continueRun` | `harness.run.id`, `harness.conversation.id`, `harness.turn.id`, `harness.user.id`, `harness.model`, `harness.tokens.input`, `harness.tokens.output`, `harness.cost.usd`, `harness.run.status`, `harness.step`, `harness.queue.wait_ms`, `harness.sandbox.wait_ms` |
| `model.call` | around `ModelProvider.call` | `harness.model`, `harness.tokens.input`, `harness.tokens.output` |
| `tool.call` | around the tool handler | `harness.tool.name`, `harness.tool.call_id`, `harness.tool.failed` |
| `sandbox.start` | container creation in `DockerSandboxExecutor`, pod creation in `KubernetesSandboxExecutor` | `harness.sandbox.backend`, `harness.sandbox.cold_start`, `harness.run.id` |
| `workspace.hydrate`, `workspace.checkpoint` | around the snapshot store | `harness.workspace.scope` |

A run id finds its trace in Tempo with `{ ."harness.run.id" = "<run id>" }`. The cost attribute is priced
from `ModelRates`, the same table and the same rule as `web/src/lib/rates.ts`: a model with no published
rate gets no cost attribute rather than a guessed one.

## Why it is optional

`com.agent.app.telemetry.Telemetry` compiles against the OpenTelemetry **API** only. The SDK and the OTLP
exporter come from the OpenTelemetry java agent, which the image already carries (`OTEL_JAVA_AGENT` in
`run-app.sh`) and which reads `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`. With no agent attached,
`GlobalOpenTelemetry` holds the no-op implementation: every span call returns a no-op, nothing is
buffered, and the service starts and runs exactly as it did before the instrumentation existed. That is a
test, not a claim: `TelemetryTest.withoutAnSdkEverySpanIsANoOpAndNothingIsRecorded`.

## The dashboard on a single box

`deploy/box/observability/install.sh` installs Tempo, Prometheus and Grafana as plain binaries and
publishes Grafana at `/grafana/` through the nginx that already fronts the harness, behind basic auth
(password in `/root/observability.env`). Tempo, Prometheus and Grafana all listen on `127.0.0.1` only;
none of them is reachable from the internet except through that authenticated path.

The app sends OTLP to the collector on `127.0.0.1:4318`; the collector (`deploy/box/observability/collector.yaml`)
forwards to Tempo on `127.0.0.1:14317` and, as before, to AWS X-Ray. Tempo keeps 72 hours of traces and
writes span metrics (`traces_spanmetrics_*`) into Prometheus, which is what the dashboard's aggregate
panels read.

The dashboard (`theharness — where a run spends its time`) has a stat per kind of work, a p95-per-span
timeseries, a panel putting sandbox startup against the 1.6 s warm floor, a bar chart of average time per
harness step, and a table of run traces where clicking a trace id opens its timeline.

### Measured on the box, 20 December 2026

One real run through `POST /chat` on `harness.microps.in`, `gpt-4o-mini`, trace `6b27a2b6…`:

| Span | Duration |
| --- | --- |
| `run` (whole run, completed) | 11.114 s |
| `model.call` ×3 | 4.046 s, 3.755 s, 2.475 s |
| `tool.call` `write_file` | 0.029 s |
| `tool.call` `run_command` | 0.374 s |
| `sandbox.start` (docker, cold) inside it | 0.273 s |

6,180 input tokens and 58 output tokens, $0.000962 at `gpt-4o-mini`'s published rate, 117 spans in the
trace including the agent's own HTTP, JDBC and Redis spans.

Read it the way the load numbers are read: on an idle box a container starts in a fraction of a second and
the model is the whole run. Under contention the same `sandbox.start` span is the one that grows, which is
the reason it is a span of its own.

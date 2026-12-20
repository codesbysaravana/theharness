# HTTP API

Every route the harness serves, with its request shape, its answers and the status codes it uses.

All routes except `/health` require `Authorization: Bearer <jwt>` and answer `401` without one, `503` when the authentication service cannot be reached.

`GET /metrics` is a separate listener on `METRICS_PORT` (9091, bound to `METRICS_BIND`, `127.0.0.1` by default): Prometheus text with JVM heap, GC and the harness's own meters. It has no auth, which is why it does not share the API port. What is on it, and the alert that watches `/health`, are in [operations.md](operations.md).

| Method | Path | What it does |
| :--- | :--- | :--- |
| `GET` | `/health` | Liveness: `status`, plus `active_runs`, `max_concurrent_runs`, `queued_runs` (the queue depth right now), `max_queued_runs` and `max_runs_per_user` |
| `POST` | `/chat` | Start a run. `{"prompt": "..."}`, optional `"async": true` to return `202` with the run id immediately, optional `"conversation_id": "..."` to add the run to an existing conversation as a new turn |
| `POST` | `/resume` | Continue a run from its checkpoint. `{"run_id": "...", "retry_running": false, "async": false}` |
| `GET` | `/runs` | Every run the caller owns, newest first |
| `GET` | `/runs/{id}` | One run: status, steps, tool calls, trace events, and its timeline (`admitted_at`, `first_model_call_at`, `first_tool_call_at`, `sandbox_ready_at`, `startup_ms`, `total_ms`), see [Startup](operations.md#startup) |
| `GET` | `/runs/{id}/events` | SSE stream: `snapshot`, `update`, `done`, and `delta` while a model call is streaming (see [Streaming](architecture.md#streaming)) |

```bash
TOKEN="<jwt from the authentication service>"

curl -s http://localhost:8082/health

curl -s -X POST http://localhost:8082/chat \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"prompt": "What files are in the workspace?"}'

curl -s -N http://localhost:8082/runs/<run-id>/events \
  -H "Authorization: Bearer $TOKEN"
```

| Status | When |
| :--- | :--- |
| `400` | Malformed JSON, missing `prompt`, missing `run_id`, a run id or conversation id that is not path-safe |
| `401` | No token, expired token, bad signature, or a session revoked in Redis |
| `403` | The run belongs to a different user |
| `404` | The run or the conversation does not exist |
| `409` | `resume` hit a tool call left `RUNNING` and `retry_running` is false; or the run is already locked by another request |
| `429` | Either `MAX_CONCURRENT_RUNS` runs are active and the queue (`MAX_QUEUED_RUNS`) is full or the run waited `RUN_QUEUE_WAIT_SECONDS` without a slot, or this caller already has `MAX_RUNS_PER_USER` runs in flight; the response carries `Retry-After` |
| `500` | OpenAI error, `Exceeded max tool call steps (N)`, or an unhandled fault |
| `503` | The authentication service is unreachable |


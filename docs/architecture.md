# Architecture notes

The parts the README leaves out: how a conversation is stored and compacted, how the trace streams,
how auth is checked, and what the startup clock actually measures.

## Conversations and turns

A run is one execution. A conversation is what a person comes back to, and it is what owns the workspace.

- A **conversation** has an id, an owner, a title (the first line of the message that started it), timestamps, and its turns in order. It is one JSON file under `conversations/`, replaced atomically on every write.
- A **turn** is one user message and the run that executed it: the message, the run id, the assistant's answer, and a status. Turns are stored inside their conversation, so appending one is a single write.
- A **run** carries `conversationId` and `turnId`. The trace, the tool calls and the checkpoints stay on the run.

The first model call of a turn carries the conversation so far: earlier user messages and earlier assistant answers, as text. Tool calls and their output are never replayed into a later turn, because a result from a run that already finished is not something the next turn can act on, and it would grow every turn's context for nothing.

Past `CONVERSATION_HISTORY_TOKEN_BUDGET` (6000 tokens, estimated at four characters to a token) the last two turns stay verbatim and the turns before them are cut down to one line each in a single digest, which says how many turns it dropped. The digest is built in `ConversationCompactor` rather than by another model call: a model-written summary would add a request and a failure mode to the path that runs before a turn's first token.

A run made before conversations existed is migrated at startup: it gets a conversation with one turn, and its `workspaces/<runId>` directory moves under that conversation. Running the migration again is a no-op.

## Streaming

`GET /runs/{id}/events` is a server-sent event stream: one `snapshot` when the client connects, an `update` on every checkpoint, and `done` when the run reaches a terminal state. While a model call is running with output streaming on (the default; `STREAM_MODEL_OUTPUT=false` turns it off, and the stub provider never streams), the stream also carries `delta` events, `{"kind":"text"|"reasoning","text":"..."}`, one per piece of model output as it arrives. A client that connects in the middle of a call is first sent what that call has produced so far, one `delta` per kind. Deltas are not stored: when the call finishes the output is in the run record and the next `update`, and the live text is dropped. A client that only wants checkpoints can ignore `delta`. Subscribers are held in-process by `RunEventBus`, so a harness restart drops open streams. The console does not reconnect when that happens: it falls back to one fetch of the run, and you reopen the stream by reloading the run view.

## Auth

Every route except `/health` needs a bearer token. `AuthVerifier` checks the HS512 signature locally with `JWT_SECRET`, then asks the authentication service (`GET /validate`) whether the session is still alive in Redis on every request, with no cache in front of it, so a logout or an account deleted through `DELETE /account` takes effect on the very next request. An account row deleted straight in the database instead ends its sessions within `AUTH_RECONCILE_SECONDS` (60 by default, `0` turns the sweep off), because nothing in Postgres can reach into Redis and the auth service sweeps for those accounts on that interval. The authentication service and the harness have to share the same `JWT_SECRET`.


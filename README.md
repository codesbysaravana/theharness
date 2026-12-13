# ⚡ theharness

> **A Java 21 agent harness: Netty at the edge, virtual threads for the slow work, the OpenAI Responses API in the middle. With the authentication service and the console it needs around it.**

[![Java](https://img.shields.io/badge/Java-21-orange?logo=openjdk&logoColor=white)](https://openjdk.org/projects/jdk/21/)
[![Netty](https://img.shields.io/badge/Netty-4.2.21.Final-00A98F)](https://netty.io/)
[![OpenAI Responses API](https://img.shields.io/badge/OpenAI-Responses%20API-412991?logo=openai&logoColor=white)](https://platform.openai.com/docs/api-reference/responses)
[![Jackson](https://img.shields.io/badge/Jackson-2.18.2-blue)](https://github.com/FasterXML/jackson-databind)
[![JUnit 5](https://img.shields.io/badge/JUnit-5.11.0-25A162?logo=junit5&logoColor=white)](https://junit.org/junit5/)

Three parts, three toolchains, deliberately uncoupled. The Maven build reads only `src/main/java`; `web/` and `authentication/` are separate builds and neither ends up in the jar.

| Part | What it is | Build | Binds |
| :--- | :--- | :--- | :--- |
| `src/main/java` + `pom.xml` | the harness server | Maven | `8082` |
| `authentication/` | sign-in, sessions, tokens | Gradle | `8082` (clashes, see below) |
| `web/` | the console | npm + Vite | `5173` in dev |

## What works today

**Harness**
- `GET /health` returns `{"status":"ok"}`.
- `POST /chat {"prompt":"..."}` runs the agent loop and returns `{"run_id":"...","response":"..."}`.
- `POST /resume {"run_id":"...","retry_running":false}` continues a run from its last checkpoint instead of starting over.
- The loop posts to `/v1/responses`, runs whatever `function_call`s come back, then continues with `previous_response_id`, up to 5 steps. Hitting the cap fails the run with `Exceeded max tool call steps (5)`.
- One tool is registered, `get_current_time`. Tools are records in a `ToolRegistry`, so adding one is a single `register` call.
- Every step is checkpointed to `runs/<runId>.json` with an atomic write. That file is what makes `resume` work.

**Authentication** (`authentication/`)
- `POST /login`, `POST /refresh`, `GET /me`, `POST /logout`, `GET /health`.
- Argon2id hashing, HS512 JWTs, Redis sessions with a 30 minute idle TTL, refresh rotation with a 10 second grace window and replay detection.
- `POST /signup` exists at the HTTP level. The console has no sign-up screen on purpose: create the admin account once, then treat it as fixed.

**Console** (`web/`)
- Runs list, single run view with a streamed trace, tool calls and their output, sign-in card, 404.
- It reads mock data today. `web/src/lib/harness.ts` is the only module that knows where data comes from.

## What is not wired yet

The pieces look more finished than they are, so:

- The harness has no `GET /runs` and no event stream. The console reads fixtures, not your `runs/` folder.
- The console's sign-in calls a mock function. It does not call the authentication service.
- The harness does not check tokens. Nothing protects `/chat` today.
- Both servers bind `8082`, so they cannot run side by side until one moves.
- The three parts share no config and no build.

## Run it

**Harness** (JDK 21+, Maven 3.8+, `OPENAI_API_KEY` in the environment or a `.env` at the repo root)

```bash
mvn test
mvn compile exec:java -Dexec.mainClass="com.agent.app.App"
```

**Authentication** (JDK 21+, Gradle, `DATABASE_URI` and `REDIS_URI` in `authentication/.env`)

```bash
cd authentication && gradle run
```

**Console** (Node 20+)

```bash
cd web && npm install && npm run dev
```

## Layout

```text
src/main/java/com/agent/app/   Netty bootstrap, router, LLM loop, tool registry, run store
src/test/java/                 config, virtual-thread dispatch, tool-loop tests
authentication/                auth service: JWT, Argon2id, Redis sessions, own Gradle build
web/                           console: React + Vite, mock data layer, see web/README.md
runs/                          run snapshots written at runtime (gitignored)
```

## ✨ Why AgentHandler?

- **Zero-Framework Footprint** — Built directly on `netty-all`, `jackson-databind`, and Java's standard `java.net.http.HttpClient`. No Spring, no reflection magic, no hidden middleware.
- **Non-Blocking Edge + Virtual Thread Core** — Netty's event loop never blocks on LLM latency; `LLMService.generateAsync(...)` offloads execution to `Executors.newVirtualThreadPerTaskExecutor()` and marshals replies safely back to the channel's executor.
- **Native OpenAI Responses API Agent Loop** — Supports multi-turn tool execution via `previous_response_id` and `function_call_output` chaining (up to `5` tool-call steps per prompt).
- **Plug-and-Play `ToolRegistry`** — Define tools as concise Java `record`s with JSON Schema parameters (or `null` for parameterless tools) and register them in seconds.
- **Resilient Tool Sandboxing** — Unknown tool invocations and runtime exceptions inside tool handlers are caught and fed back to the model as structured text rather than crashing the request loop.
- **Zero-Dependency `.env` Loader** — Reads `OPENAI_API_KEY` from environment variables first, seamlessly falling back to a local `.env` file.

---

## 🏗️ Architecture & Request Flow

```mermaid
flowchart LR
    Client([HTTP Client]) --> Codec[HttpServerCodec]
    Codec --> Agg["HttpObjectAggregator (64 KB max)"]
    Agg --> Disp[DispatcherHandler]
    Disp --> Router{"Router (METHOD:path)"}

    Router -->|GET /health| Health["200 OK - status: ok"]
    Router -->|POST /chat| Handler[OpenaiHandler]
    Router -->|No Match| NotFound["404 Not Found"]

    Handler -->|Virtual Thread| LLM["LLMService (Agent Loop <= 5 steps)"]
    LLM <-->|POST /v1/responses| OpenAI[("OpenAI API (gpt-5-nano)")]
    LLM <-->|function_call / output| Tools[(ToolRegistry)]
```

### Multi-Step Tool Execution Loop

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant N as Netty EventLoop (OpenaiHandler)
    participant V as Virtual Thread (LLMService)
    participant O as OpenAI /v1/responses
    participant T as ToolRegistry

    C->>N: POST /chat {"prompt": "What time is it?"}
    N->>V: generateAsync(prompt)
    V->>O: POST {model: "gpt-5-nano", input, tools}
    O-->>V: response (id: resp_1, output: [function_call: get_current_time])
    V->>T: runTool("get_current_time", args)
    T-->>V: "2026-12-12T21:54:15+05:30[Asia/Calcutta]"
    V->>O: POST {previous_response_id: "resp_1", input: [function_call_output]}
    O-->>V: response (id: resp_2, output: [message: output_text])
    V-->>N: CompletableFuture completes
    N-->>C: 200 OK {"response": "..."}
```

---

## 📡 HTTP API

### `GET /health`

Lightweight liveness probe.

```bash
curl -s http://localhost:8082/health
```

```json
{"status":"ok"}
```

### `POST /chat`

Sends a prompt to the agent harness. If the model decides to invoke registered tools (such as the built-in `get_current_time` tool), `LLMService` executes them automatically and returns the final synthesized answer.

```bash
curl -s -X POST http://localhost:8082/chat \
  -H "Content-Type: application/json" \
  -d '{"prompt": "What is the current server time?"}'
```

**PowerShell:**

```powershell
Invoke-RestMethod -Method Post -Uri http://localhost:8082/chat `
  -ContentType "application/json" `
  -Body '{"prompt": "What is the current server time?"}'
```

#### Responses

| Status | Condition | Example Body |
| :--- | :--- | :--- |
| `200 OK` | Agent returned a final text message | `{"response": "The current server time is ..."}` |
| `400 Bad Request` | Malformed JSON or missing/blank `prompt` | `{"error": "Missing 'prompt' field"}` |
| `404 Not Found` | Unregistered HTTP method or path | `{"error": "Route not found: GET /unknown"}` |
| `500 Internal Server Error` | OpenAI API error, max tool steps exceeded, or unhandled fault | `{"error": "OpenAI API error (401): ..."}` |

---

### `POST /resume`

Continues a run from its last checkpoint instead of starting over. Use the `run_id` from a failed or interrupted `/chat` call. The run snapshot in `runs/<runId>.json` is the state.

```bash
curl -s -X POST http://localhost:8082/resume \
  -H "Content-Type: application/json" \
  -d '{"run_id":"<run-id>","retry_running":false}'
```

| Status | Condition | Example Body |
| :--- | :--- | :--- |
| `200 OK` | Run finished or was already finished | `{"run_id":"<run-id>","response":"..."}` |
| `400 Bad Request` | Missing `run_id`, or no snapshot for it | `{"error":"Run not found: <run-id>"}` |
| `409 Conflict` | A tool call was interrupted mid-execution and `retry_running` is `false` | `{"error":"Tool call 'get_current_time' (...) was interrupted while RUNNING; resume with retryRunning=true to re-execute"}` |

`retry_running: true` re-executes a tool call that was left in `RUNNING`. Use it when you know the tool is safe to run twice.

## 🛠️ Registering Custom Tools

Tools are modeled as a Java `record` in `com.agent.app.tools.Tool`:

```java
public record Tool(
        String name,
        String description,
        ObjectNode parameters,
        Function<JsonNode, String> handler
) {}
```

Register your own tool in `App.java` (or anywhere you wire up `ToolRegistry`) using Jackson to define a JSON Schema `ObjectNode` for parameters—or pass `null` for a zero-argument tool (which `ToolRegistry` automatically serializes as `{"type":"object","properties":{}}`):

```java
ObjectMapper mapper = new ObjectMapper();
ObjectNode params = mapper.createObjectNode();
params.put("type", "object");
ObjectNode props = params.putObject("properties");
props.putObject("a").put("type", "integer");
props.putObject("b").put("type", "integer");
params.putArray("required").add("a").add("b");

tools.register(new Tool(
        "add_numbers",
        "Adds two integers together and returns the sum.",
        params,
        args -> String.valueOf(args.path("a").asInt() + args.path("b").asInt())
));
```

### Built-in Tool

| Tool Name | Description | Parameters | Implementation |
| :--- | :--- | :--- | :--- |
| `get_current_time` | Returns the current server date and time with timezone. | None (`null`) | `ZonedDateTime.now().toString()` |

---

## ⚙️ Runtime Configuration & Defaults

| Setting | Current Value | Defined In |
| :--- | :--- | :--- |
| HTTP Port | `8082` | `App.java` |
| Max Request Body | `65,536` bytes (`HttpObjectAggregator`) | `App.java` |
| OpenAI Endpoint | `https://api.openai.com/v1/responses` | `LLMService.java` |
| Default Model | `gpt-5-nano` | `LLMService.java` |
| Max Tool Loop Steps | `5` (`MAX_TOOL_STEPS`) | `LLMService.java` |
| HTTP Connect Timeout | `10s` | `LLMService.java` |
| HTTP Request Timeout | `60s` | `LLMService.java` |
| Execution Thread Model | Virtual Threads (`newVirtualThreadPerTaskExecutor`) | `LLMService.java` |
| Run Store | `runs/<runId>.json`, one atomic write per step | `FileRunStore.java` |

---

## 🧪 Testing

The test suite uses **JUnit 5** and covers configuration loading, virtual-thread dispatch, exception propagation, and multi-step tool-calling behavior without hitting live OpenAI endpoints:

- `ConfigTest` — Validates `.env` key/value parsing, comment ignoring, and graceful handling of missing files.
- `LLMServiceTest` — Verifies `generateAsync` executes on a `VirtualThread`, wraps failures in `CompletionException`, and executes multi-round `function_call` -> `function_call_output` chaining via `previous_response_id`.
- `AppTest` — Baseline test scaffold.

Run all tests with:

```bash
mvn test
```

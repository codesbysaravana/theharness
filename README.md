# ⚡ AgentHandler (`theharness`)

> **A lean, framework-free Java 21 AI agent harness built on Netty, Virtual Threads, and the OpenAI Responses API.**

[![Java](https://img.shields.io/badge/Java-21-orange?logo=openjdk&logoColor=white)](https://openjdk.org/projects/jdk/21/)
[![Netty](https://img.shields.io/badge/Netty-4.2.21.Final-00A98F)](https://netty.io/)
[![OpenAI Responses API](https://img.shields.io/badge/OpenAI-Responses%20API-412991?logo=openai&logoColor=white)](https://platform.openai.com/docs/api-reference/responses)
[![Jackson](https://img.shields.io/badge/Jackson-2.18.2-blue)](https://github.com/FasterXML/jackson-databind)
[![JUnit 5](https://img.shields.io/badge/JUnit-5.11.0-25A162?logo=junit5&logoColor=white)](https://junit.org/junit5/)

**AgentHandler** strips away heavy web frameworks and bloated SDKs to give you raw, high-concurrency control over an LLM agent server. Incoming HTTP requests hit a non-blocking **Netty NIO** pipeline, hand off blocking LLM & tool execution to **Java 21 Virtual Threads**, and run an autonomous multi-step **function-calling loop** against OpenAI's `/v1/responses` endpoint.

---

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

## 📁 Project Structure

```text
agenthandler/
├── pom.xml                                                  # Maven config (Java 21, Netty, Jackson, JUnit 5)
├── .env                                                     # Local environment variables (gitignored)
└── src/
    ├── main/java/com/agent/app/
    │   ├── App.java                                         # Netty ServerBootstrap, tool wiring, route registration (port 8082)
    │   ├── config/
    │   │   └── Config.java                                  # Env + .env configuration loader (OPENAI_API_KEY)
    │   ├── router/
    │   │   ├── Router.java                                  # ConcurrentHashMap-backed METHOD:path route table
    │   │   ├── RouteHandler.java                            # Functional interface for Netty route handlers
    │   │   └── DispatcherHandler.java                       # Inbound HTTP dispatcher, query decoding, 404/500 handling
    │   ├── handlers/
    │   │   └── OpenaiHandler.java                           # POST /chat JSON validator, async bridge, keep-alive responses
    │   ├── services/
    │   │   └── LLMService.java                              # Virtual-thread OpenAI Responses API client & tool loop
    │   └── tools/
    │       ├── Tool.java                                    # Immutable record(name, description, parameters, handler)
    │       └── ToolRegistry.java                            # Thread-safe tool store & OpenAI function schema serializer
    └── test/java/com/agent/app/
        ├── AppTest.java                                     # Baseline smoke test
        ├── config/ConfigTest.java                           # .env parsing and missing-file tests
        └── services/LLMServiceTest.java                     # Virtual thread, failure wrapping, and tool-loop tests
```

---

## 🚀 Quick Start

### Prerequisites

- **JDK 21+** (required for Virtual Threads and `maven.compiler.release` 21)
- **Maven 3.8+**
- An **OpenAI API key**

### 1. Configure Environment

Create a `.env` file in the project root (already ignored by `.gitignore`) or export `OPENAI_API_KEY` in your shell:

```dotenv
OPENAI_API_KEY=sk-your-openai-api-key
```

> **Precedence:** `Config.get(key)` checks `System.getenv(key)` first and falls back to `.env` if unset or blank.

### 2. Build & Run Tests

```bash
mvn test
```

### 3. Start the Server

Run `com.agent.app.App` directly from your IDE, or via Maven:

```bash
mvn compile exec:java -Dexec.mainClass="com.agent.app.App"
```

Once booted, you should see:

```text
Registered tool: get_current_time
Registered route: GET /health
Registered route: POST /chat
Server started on port 8082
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

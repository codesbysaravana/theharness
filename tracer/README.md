# Test case call tracer (POC)

Takes test cases (manual steps, Gherkin, or JUnit tests) and reports the exact classes and methods
each step can reach, with call-site lines, plus what actually ran when the linked JUnit test executed.
No LLM: calls are resolved by javac itself, and runtime calls are recorded by the JDK debugger.

```powershell
.\tracer\run.ps1             # build, static call graph, report
.\tracer\run.ps1 -Runtime    # also trace the linked JUnit tests (about 15 s per test)
# open tracer\build\report.html  (machine-readable copy: tracer\build\report.json)
```

Needs JDK 21 and Python 3. Maven is used from PATH or from `tracer\.tools`.

## How it works

| Piece | What it does |
|---|---|
| `StaticCallGraph.java` | Compiles `src/main/java` and `src/test/java` with the javac API and records every call, constructor, method reference and lambda, resolved to the exact method. Interface calls fan out to every project implementation. Calls that leave the process (HTTP client, processes, files, Netty writes, JDBC, Redis) are kept as leaves. Finds entry points: `addRoute(...)` HTTP routes, `new Tool("name", ...)` model tools, `scheduleAtFixedRate` jobs, `main`, JUnit tests, and Spring annotations (`@GetMapping`, `@Scheduled`, `@KafkaListener`, ...). |
| `RuntimeTracer.java` | Runs a JUnit test in a child JVM with a breakpoint on the first instruction of every project method and records each hit's stack, so it can build a call tree for every thread. |
| `trace.py` | Reads the test cases, maps each step to entry points, walks the graph, compares with the runtime trace, writes the report. |
| `step-rules.json` | Step text patterns mapped to entry points, plus hints for calls the compiler cannot follow. |

In the report, `ran` / `not run` show whether the linked test executed a method.
"Ran beneath the steps but not predicted" lists real gaps in the static picture.
A large "not run" count usually means the test stubs part of the path; for example, `OpenaiHandlerTest` replaces `LLMService` with a stub.

## Adding test cases

Drop files into `tracer/testcases/`; every `.feature` and `.csv` there is picked up.

**Gherkin** (`.feature`):

```gherkin
@HARN-210 @junit:OpenaiHandlerTest#chatReturnsRunIdAndResponse
Scenario: Start a chat run
  Given a user signed in with a valid JWT
  When the user sends POST /chat with a prompt
  And the model calls read_file
  And something unusual happens [entry: http:GET /runs/{id}]
```

**Jira / Xray / TestRail / Zephyr export** (`.csv`, one row per step; empty key = same test as the row above).
Recognised columns: `Test Key`/`Issue Key`/`ID`, `Summary`/`Title`, `Step`/`Action`, `Data`, `Expected Result`,
`JUnit` (optional, `Class#method`), `Labels`.

**Automated tests only**: `.\tracer\run.ps1 -Junit OpenaiHandlerTest#chatReturnsRunIdAndResponse`.

## How a step finds its code (in this order)

1. `[entry: ...]` written in the step, or an `@entry:...` tag on the scenario.
2. An HTTP verb and path in the text (`POST /chat`, `GET /runs/abc123` matches `/runs/{id}`).
3. A model tool name in the text (`read_file`, `git_push`, ...).
4. A rule in `step-rules.json`, for example:
   ```json
   {"pattern": "\\bcancel\\w* (the |a )?(running )?run\\b", "entries": ["http:POST /runs/{id}/cancel"]}
   ```

Steps that match nothing are shown in orange. Add a rule, or put the endpoint or tool name in the step.
Entry ids are listed in the report's "Entry point catalog". `node:<regex>` targets any method directly,
e.g. `node:^com\\.agent\\.app\\.auth\\.AuthVerifier#verify\\(`.

When a new feature adds a route, tool or scheduled job, it is discovered automatically on the next run.
Only a new *registration style* (e.g. a different router API) needs a line in the constants at the top
of `StaticCallGraph.java`.

## Limits

- Static trees show what *can* run (every branch, every implementation); the runtime trace shows what *did* run for one test.
- Calls through reflection or handlers picked at runtime need a `dispatch` hint in `step-rules.json`
  (the model choosing a tool is already covered).
- The runtime trace covers JUnit tests; tracing a running server is the same technique attached to a live JVM, not built here.

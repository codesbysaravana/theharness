# Testing

What `mvn test` covers, suite by suite, what it does not cover, and what CI runs.

`mvn test`, 288 tests, JUnit 5, no network and no Docker needed. Measured on a fresh clone of `b0a5f12` on
20 December 2026 with JDK 21 and Maven 3.9.9: 288 run, 0 failed, 8 skipped, the skips being the Postgres,
Redis and S3 tests, which skip when those services are absent and run in CI where they are up. Use
`mvn clean test` once a test file has changed: Maven recompiles only the sources whose timestamps moved, so
an incremental build can pass while a test file no longer compiles, and the first clean build is CI's.

| Suite | What it covers |
| :--- | :--- |
| `DockerCommandToolTest` | The exact `docker run` arguments (mount, limits, labels, network), adoption by recorded id and by name, waking a stopped container, recreating a missing one, refusing a run id that escapes the workspace root, reaping, the orphan sweep, output formatting and timeouts |
| `DockerSandboxExecutorTest` | Container lifecycle against a fake docker binary: creation, reuse, eviction, cancel mid-command, and the orphan sweep |
| `WorkspaceFileToolsTest` | `read_file`, `write_file` and `edit_file` inside the workspace, and their refusal to leave it |
| `WorkspaceScanToolsTest` | `list_files` and `search_text`: what they list and match, what they skip, literal versus regex, case sensitivity, the depth, entry and result caps and their markers, glob filters, and their refusal to leave the workspace |
| `WorkspaceGitToolsTest` | `git_commit` and `get_diff`: the author and committer they force, what a commit stages and leaves alone, its refusal when nothing is staged or the repository sits outside the workspace, the diff of tracked and untracked files together, its scoping and its cap, `git_commit` never pushing, and `git_push` refusing with no token and pushing a branch with one |
| `LLMServiceTest` | Virtual-thread dispatch, tool-call chaining through `previous_response_id`, the `RUNNING`-call guard, a real `FileRunStore` across a simulated restart, and the sandbox being reaped when a run completes |
| `LLMServiceConversationTest` | A second turn in a conversation running in the workspace the first turn built, the conversation id surviving a save, and starting in a conversation that does not exist writing no run |
| `LLMServiceHistoryTest` | What the first call of a turn carries: earlier turns as text, never a tool result, nothing from a turn that failed, and the digest once the budget is passed |
| `FileConversationStoreTest`, `ConversationServiceTest` | The conversation file round trip, ordering, overwrite in place, rejected ids, append order, finishing a turn twice, foreign and missing conversations, and concurrent appends from eight threads |
| `ConversationCompactorTest` | Under budget, over budget, the last two turns staying whole when they alone are too big, and the digest dropping its oldest lines first |
| `ConversationMigrationTest` | A pre-conversation run getting a conversation and its directory moved, a second pass changing nothing, an interrupted migration being reused rather than duplicated |
| `WorkspaceManagerTest` | Run and conversation directories, traversal and symlink rejection, and pruning that never deletes the directory holding the conversations |
| `RunEventBusTest` | Fan-out per run id, unsubscribe, a listener that throws |
| `OpenaiHandlerTest` | Request validation, error mapping, and the SSE stream end to end over an embedded channel |
| `AuthFilterTest`, `ConfigTest`, `AppTest` | JWT verification and rejection, `.env` parsing, the Netty scaffold |
| `StubModelProviderTest` | The stub answering with no HTTP call at all, its fixed wait and token count, and a reply shaped like the real Responses API |
| `NginxLimitsTest` | The per-IP limits in `deploy/nginx` staying above the harness's own cap, and sign-in keeping its tight bucket |
| `UserRunCapTest` | One user cannot take every slot: the cap refuses the run past it with the wait it should, another user is admitted while the first is full, and the slot comes back on completion, on failure, on cancellation and after a restart, with a cap of `0` meaning no limit |
| `HarnessMetricsTest` | The meters a scraper reads: a completed run counted once with its duration, a failed and a cancelled run counted under their outcome, the queue and in-flight gauges, and a request labelled by route template and status, never by run id |
| `ConversationLockTest` | Two services over one directory not losing each other's turns, an append waiting for a lock somebody else holds, and the lock map emptying once nobody holds one |
| `ConversationHandlerTest` | The conversation routes: create, list the caller's own newest first, get every turn in order with its run and answer, a running turn staying visible, another user's conversation refused, and the page size |
| `FileRunStoreListRecentTest` | A page of the newest runs parsing only the records it returns, counted rather than timed |
| `HostFetchToolsTest` | `fetch_url` and `git_clone`: the allowlist, a refused host never contacted, plain http, credentials and other ports refused, a redirect checked like the first request, the byte cap, and the clone running real git into the workspace |
| `RepoCacheTest` | One mirror per repository, a mirror past the TTL refreshed and a fresh one not, a failed refresh letting the caller clone directly, and no half-made mirror left behind |
| `SandboxImageTest` | The startup check: an image already there, a tarball loaded instead of built, a build when there is no tarball, a broken tarball falling through to a build, and the error when there is nothing to load and nothing to build |
| `RunRecordTest` | The copy the event bus hands out carries every field, and the copy written to disk keeps everything except the events |
| `InstructionsCoverEveryToolTest` | Every tool the registry is built with is named in the standing instructions the model is sent |
| `DockerSandboxIT` | The one test that starts a real container, under `mvn -Pdocker-it verify`: it builds `sandbox/`, runs a command as uid 1000, and checks that a command which prints after it sleeps keeps its output and its own exit code |

The console has its own tests, with no framework and no network: `cd web && npm test` runs `node --test test/*.test.ts` over the diff reader, the tool-call mapping and the rate table that prices a call.

What `mvn test` does not do: start a container. The git tools are the exception to the fakes: they run real `git` in a temp directory, and skip themselves when git is not on the PATH. Every Docker call is asserted against a fake executor, so a broken `sandbox/Dockerfile` or a Docker version that rejects a flag is what `DockerSandboxIT` is there to catch: it builds the image, runs a command in it, and reads the output and exit code back. It is a `*IT` class, so surefire never runs it, and it needs Docker on the machine.

CI runs four jobs on every push and every pull request (`.github/workflows/ci.yml`): `mvn -B -ntp test -Dtest.postgres=true -Dtest.redis=true -Dtest.s3=true` on Ubuntu with JDK 21 (Temurin) and the `~/.m2` cache, against throwaway Postgres 16, Redis 7 and an S3 stand-in, with a step that fails the job if a live test skipped instead of running; `mvn -B -ntp -Pdocker-it verify` with Docker available for `DockerSandboxIT`; `npm ci && npm test` in `web/` on Node 22; and `./gradlew test` in `authentication/` on JDK 21. The first job needs the three services and no Docker.


# Authentication service

Sign-in, sessions and tokens for **theharness**. Extracted from the Microps project, now living here as a Gradle subproject of this repo. It is not part of the harness jar and does not share a build with it.

Built from scratch on Netty, PostgreSQL (Neon) and Redis (Upstash) with Lettuce. No Spring Boot. Raw Netty HTTP, hand-wired async pipelines, atomic Redis Lua scripts.

## Where it lives now

- Source: `authentication/`, built with Gradle (`authentication/build.gradle`), not Maven.
- The harness (`src/main/java/com/agent/app`) has no dependency on it and does not import a single class from it.
- Both bind `8082`, so they cannot run at the same time. Move one of them before wiring them together.

## How the harness will call it

Nothing is wired yet. The intended shape, and the reason the endpoints are what they are:

1. The console posts `{email, password}` to `POST /login` and gets back `accessToken` and `refreshToken`.
2. The console holds the access token and sends it as `Authorization: Bearer <token>` on harness requests.
3. The harness either validates that JWT itself (HS512, shared secret) or calls `GET /me` with the bearer token and lets this service decide. `/me` is the source of truth either way, because it checks the Redis session as well as the signature, so a logout takes effect immediately.
4. When the access token expires, the console calls `POST /refresh` with the refresh token and swaps both tokens. Two tabs submitting the same refresh token within 10 seconds get the same new pair rather than a logout.
5. `POST /logout` destroys the session in Redis, which invalidates the JWT before it expires.

None of steps 2 to 5 exist in the harness today. `/chat` is open.

## Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│  Netty NIO EventLoop (2 × CPU cores)                           │
│  ┌───────────────────────────────────────────────────────────┐  │
│  │  AuthHandler (channelRead0)                               │  │
│  │  Fast path: /health, JWT validation (nanoseconds)         │  │
│  │  Async path: .whenComplete() callbacks from futures       │  │
│  └───────────────┬───────────────────────────────────────────┘  │
│                  │ CompletableFuture.supplyAsync(...)            │
│                  ▼                                              │
│  ┌───────────────────────────────────────────────────────────┐  │
│  │  BLOCKING_EXECUTOR (8–32 threads, 1000-item queue)        │  │
│  │  JDBC queries (PostgreSQL) + Argon2id hashing (50–100ms)  │  │
│  │  AbortPolicy: rejects with 503 if queue saturates         │  │
│  └───────────────┬───────────────────────────────────────────┘  │
│                  │ .thenCompose(...)                             │
│                  ▼                                              │
│  ┌───────────────────────────────────────────────────────────┐  │
│  │  Lettuce Async (RedisAsyncCommands)                       │  │
│  │  Session CRUD via atomic Lua scripts (1 roundtrip each)   │  │
│  │  Refresh token rotation via Lua state machine             │  │
│  └───────────────────────────────────────────────────────────┘  │
└─────────────────────────────────────────────────────────────────┘
```

---

## Tech Stack

| Layer | Technology | Why |
|---|---|---|
| **HTTP Server** | Netty 4.1 (NIO) | Non-blocking event-driven I/O, handles thousands of connections on few threads |
| **Database** | PostgreSQL via Neon (serverless) | User storage with HikariCP connection pooling |
| **Session Store** | Redis via Upstash (TLS) | Async session management with Lettuce client, atomic Lua scripts |
| **Password Hashing** | Argon2id | Memory-hard, GPU-resistant (3 iterations, 64MB memory, parallelism 1) |
| **JWT** | JJWT (HS512) | Short-lived access tokens with embedded `sid` and `userId` claims |
| **JSON** | Gson | Serialization/deserialization with custom `Instant` type adapter |
| **Build** | Gradle | Single `gradle run` to compile and start |

---

## API Endpoints

| Method | Route | Auth | Description |
|---|---|---|---|
| `GET` | `/` | No | Service identifier |
| `GET` | `/health` | No | Health check (`{"status": "UP"}`) |
| `POST` | `/signup` | No | Register new user → returns `accessToken` + `refreshToken` |
| `POST` | `/login` | No | Authenticate → returns `accessToken` + `refreshToken` |
| `GET` | `/me` | Bearer Token | Protected: returns user profile (no password hash) |
| `POST` | `/logout` | Bearer Token | Destroys Redis session atomically via Lua |
| `DELETE` | `/account` | Bearer Token | Deletes the account (sets `deleted_at`) and revokes every session it holds |
| `POST` | `/refresh` | Body: `refreshToken` | Rotates refresh token with replay detection |

---

## Security Model

### Dual-Layer Request Verification
Every protected request (`/me`) passes through two independent verification layers:

1. **Layer 1 — In-Memory JWT Verification** (nanoseconds, zero I/O)
   - Validates cryptographic signature (HS512) and expiration.
   - Extracts `sid` and `userId` from claims.

2. **Layer 2 — Redis Active Session Check** (async, non-blocking)
   - Looks up `auth:sess:<sid>` in Redis.
   - If the session was deleted (logout), the request is **immediately rejected** even if the JWT hasn't expired.
   - Slides the 30-minute idle TTL forward on each valid request.

### Deleted Accounts

A token is a signature over a user id and a session id, so nothing in the token itself can tell that
the account behind it is gone. Two things end it:

1. **`DELETE /account`** marks the row deleted and revokes every session of that user in Redis in the
   same call. The harness asks `/validate` on every request, and a session that is gone is refused on
   the next one. There is no window.
2. **The session sweep** (`UserReconciler`) covers the other way an account disappears: a row deleted
   straight in Postgres, which cannot reach into Redis. Once per `AUTH_RECONCILE_SECONDS` (60 by
   default, `0` turns it off) it reads the user ids that still hold a session, asks Postgres which of
   them are gone in one `WHERE id = ANY(...)` query, and revokes the rest. One Redis scan and one
   query per interval, never on a request.

So a token belonging to an account deleted through the API stops working immediately; one belonging
to a row deleted directly in the database stops working within the sweep interval.

### Refresh Token Rotation with Replay Detection

The refresh token system implements a **grace-period state machine** to handle the classic two-tab concurrency problem:

```
              Tab A arrives (T=0)              Tab B arrives (T<10s)
ACTIVE ──────────────────────────► CONSUMED ──────────────────────────► CONSUMED
  │              Rotates to            │         Returns same cached        │
  │              (AT_2, RT_2)          │         (AT_2, RT_2) ← idempotent  │
  │                                    │                                    │
  │                                    │         Attacker arrives (T>10s)   │
  │                                    └──────────────────────────────► REVOKED
  │                                                 Full session family
  │                                                 destroyed immediately
```

- **10-second grace window**: If two browser tabs submit the same refresh token within 10 seconds, both receive the identical new token pair. No false-positive logout.
- **Replay attack**: If a stolen token is presented after the grace window expires, the **entire session family is revoked** (all tokens destroyed, user forced to re-authenticate).
- **Atomicity**: The entire rotation is executed in a single Redis Lua script (1 network roundtrip, zero race conditions).

### Overload Protection (Graceful Load Shedding)
- The `BLOCKING_EXECUTOR` thread pool uses `AbortPolicy` instead of `CallerRunsPolicy`.
- Under extreme traffic, rejected tasks return **`503 Service Unavailable`** with `Retry-After: 5` instead of hijacking Netty's I/O threads.
- Netty never freezes, even when the work queue is saturated.

### Fail-Closed Security
- If Redis is unreachable: `503 Service Unavailable` (never silently allows unauthenticated access).
- If PostgreSQL errors: `500 Internal Server Error` with sanitized message.

---

## Project Structure

```
src/main/java/com/auth/
├── Main.java                          # Netty bootstrap, port 8082
├── config/
│   └── Config.java                    # Loads DATABASE_URI from env / .env
├── domain/
│   ├── User.java                      # User entity (id, name, email, passwordHash, timestamps)
│   └── Session.java                   # Session record (sid, userId, createdAt, lastAccessedAt, absoluteExpiry)
├── dto/
│   ├── AuthResponse.java              # Response: accessToken + refreshToken + expiresIn
│   ├── LoginRequest.java              # Request: email + password
│   ├── RefreshRequest.java            # Request: refreshToken
│   └── UserProfileResponse.java       # Safe profile (excludes passwordHash)
├── handler/
│   └── AuthHandler.java               # Netty HTTP router + error handler
├── infrastructure/
│   ├── db/
│   │   ├── NeonDatabaseConnection.java # HikariCP pool with URI parsing for Neon
│   │   ├── repository/
│   │   │   └── PostgresUserRepository.java  # CRUD: createUser, findByEmail, findById
│   │   └── schema/
│   │       └── auth_schema.sql        # PostgreSQL DDL
│   └── redis/
│       ├── RedisConnection.java       # Lettuce client (TLS, .env fallback)
│       └── repository/
│           └── RedisSessionRepository.java  # Atomic Lua scripts for sessions + rotation
├── service/
│   ├── AuthService.java               # Business logic: login, signup, authenticateRequest, refreshTokens
│   ├── JwtService.java                # JWT creation + validation (HS512)
│   └── PasswordService.java           # Argon2id hash + verify
└── util/
    └── JsonUtil.java                  # Gson with Instant serializer
```

---

## Redis Key Schema

| Key Pattern | Type | TTL | Purpose |
|---|---|---|---|
| `auth:sess:<sid>` | Hash | 30 min idle | Session data (userId, createdAt, lastAccessedAt, absoluteExpiry, currentRt) |
| `auth:user:<userId>:sessions` | Set | 7 days | Index of all active session IDs for a user; the sweep scans these keys to find users to check |
| `auth:rt:<refreshToken>` | Hash | 7 days | Active refresh token (sid, userId, status: ACTIVE) |
| `auth:rt_consumed:<oldRt>` | Hash | **10 seconds** | Grace-period storage for two-tab concurrency (newRt, newAt) |

---

## Running Locally

```bash
# Prerequisites: Java 21, Gradle 9.x

# 1. Set up .env with your Neon + Upstash credentials
DATABASE_URI=postgresql://user:pass@host/db?sslmode=require
REDIS_URI=rediss://default:token@host:6379

# 2. Compile and run
gradle run

# Optional: how often the sweep for deleted accounts runs (seconds, 60 by default, 0 = off)
AUTH_RECONCILE_SECONDS=60

# Server starts on http://localhost:8082
```

---

## External Services

| Service | Provider | Purpose |
|---|---|---|
| PostgreSQL | [Neon](https://neon.tech) (serverless, ap-southeast-1) | User table storage |
| Redis | [Upstash](https://upstash.com) (TLS, global) | Session store + refresh token rotation |

---

## Design Decisions

1. **Why no Spring Boot?** — Learning exercise to understand raw Netty I/O, thread pool management, and async pipeline composition without framework magic.
2. **Why Lua scripts for Redis?** — Multi-step Redis operations (HSET → EXPIRE → SADD → EXPIRE) are non-atomic when chained as individual commands. If the JVM crashes between steps, keys leak without TTLs. Lua scripts execute atomically in a single Redis roundtrip.
3. **Why `AbortPolicy` over `CallerRunsPolicy`?** — `CallerRunsPolicy` hijacks the calling thread when the queue is full. In Netty, that calling thread is the I/O EventLoop, which freezes TCP I/O for all connections. `AbortPolicy` rejects immediately with a clean 503.
4. **Why `sid.randomSecret` format for refresh tokens?** — On replay detection, we extract the `sid` prefix to identify and destroy the compromised session family without a database lookup.
5. **Why `preferIPv4Stack=true`?** — JioFiber routers return IPv6 addresses that hang during TCP handshake. Forcing IPv4 resolves connection stalls instantly.

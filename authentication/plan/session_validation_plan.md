# Architectural Plan: Session Validation & Multi-Device Session Management

---

## 1. Overview & Objectives

In the MicrOps distributed architecture:
- **`authentication/` (Netty on port 8082)** is the source of truth for identity, active sessions, and tokens.
- **Downstream Services (Spring Boot on port 8081, API Gateways, Tenant/Project services)** must verify that incoming requests possess valid, unrevoked credentials.

This plan addresses two core requirements:
1. **High-Throughput Session Validation (`GET /validate` & `POST /validate`)**:
   - Provide sub-millisecond, non-blocking token & session validation for downstream services and API Gateways.
   - Dual-layer verification without exhausting PostgreSQL connections:
     - **Layer 1 (In-Memory)**: Cryptographic signature verification (HS512) and expiration check. Nanosecond latency, zero I/O.
     - **Layer 2 (Redis)**: Non-blocking active session lookup (`auth:sess:<sid>`), verifying the session was not logged out or revoked, while sliding the 30-minute idle TTL.
   - Return user identity context (`userId`, `email`, `sid`) via response body and forwarding headers (`X-User-Id`, `X-User-Email`, `X-Session-Id`).

2. **Multi-Device Session Invalidation (`POST /logout-all`)**:
   - Allow a user to terminate all active sessions across all devices (e.g. after a password change or security alert).
   - Atomically remove all session keys indexed in `auth:user:<userId>:sessions` and invalidate associated refresh tokens.

---

## 2. Fast-Path Architecture for Downstream Validation

```
Downstream Client / Gateway
         │
         │ HTTP GET /validate (Authorization: Bearer <JWT>)
         ▼
┌──────────────────────────────────────────────────────────────┐
│ Netty I/O EventLoop (AuthHandler)                            │
│                                                              │
│  [Layer 1] In-Memory JWT Validation (nanoseconds)            │
│  - Verify HS512 cryptographic signature                      │
│  - Check exp timestamp                                       │
│  - Extract sid, userId, email (sub)                          │
│                                                              │
│  [Layer 2] Async Redis Active Check (Lettuce non-blocking)   │
│  - HGETALL auth:sess:<sid>                                   │
│  - If missing/expired -> 401 Unauthorized                    │
│  - If active -> Touch idle TTL (sliding window)              │
│                                                              │
│  * ZERO PostgreSQL queries consumed on the critical path *  │
└──────────────────────────────┬───────────────────────────────┘
                               │
                               ▼
              HTTP 200 OK + Identity Headers
              X-User-Id: <uuid>
              X-User-Email: <email>
              X-Session-Id: <sid>
              Body: {"valid": true, "userId": "...", "email": "...", "sid": "..."}
```

### Why Bypass PostgreSQL for `/validate`?
In standard protected routes like `/me`, the user profile contains database fields (`createdAt`, `updatedAt`, `name`). However, API Gateways and microservices call `/validate` on **every single user request**. 
- Querying PostgreSQL on every request creates an I/O bottleneck and saturates HikariCP connections.
- The JWT payload already contains signed claims: `sub` (email), `userId`, and `sid`.
- Redis verifies that the session is live.
- Downstream microservices receive trusted identity headers (`X-User-Id`, `X-User-Email`) directly from the gateway.

---

## 3. Data Flow & Endpoints

### 1. `GET /validate` & `POST /validate`
- **Headers**: `Authorization: Bearer <access_token>`
- **Behavior**:
  - Validates token signature and expiration.
  - Verifies session presence in Redis.
  - Renews 30-minute idle TTL.
- **Success Response (200 OK)**:
  ```json
  {
    "valid": true,
    "userId": "123e4567-e89b-12d3-a456-426614174000",
    "email": "user@example.com",
    "sid": "f3b9c1d0-1234-5678-9abc-def012345678"
  }
  ```
  Response Headers:
  - `X-User-Id: 123e4567-e89b-12d3-a456-426614174000`
  - `X-User-Email: user@example.com`
  - `X-Session-Id: f3b9c1d0-1234-5678-9abc-def012345678`

- **Failure Responses**:
  - `401 Unauthorized` if token missing, malformed, expired, or session was deleted.
  - `503 Service Unavailable` if Redis is unreachable (fail-closed security).

### 2. `POST /logout-all`
- **Headers**: `Authorization: Bearer <access_token>`
- **Behavior**:
  - Extracts `userId` from valid token.
  - Calls `RedisSessionRepository.revokeAllUserSessions(userId)`.
  - Atomically purges all session keys for the user and deletes `auth:user:<userId>:sessions`.
- **Success Response (200 OK)**:
  ```json
  {
    "message": "All sessions revoked successfully"
  }
  ```

---

## 4. Implementation Steps

1. **DTO**:
   - Create `SessionValidationResponse.java` (record with `valid`, `userId`, `email`, `sid`).
2. **Service Layer (`AuthService.java`)**:
   - Implement `validateSession(String authHeader)`: Non-blocking, returns `CompletableFuture<SessionValidationResponse>` using JWT parsing + `sessionRepository.getSession`.
   - Implement `logoutAll(String authHeader)`: Validates JWT, extracts `userId`, calls `revokeAll(userId)`.
3. **Repository Layer (`RedisSessionRepository.java`)**:
   - Enhance `DELETE_SESSION_LUA` to also delete `auth:rt:<currentRt>` when a session is destroyed.
4. **HTTP Handler (`AuthHandler.java`)**:
   - Add routes:
     - `GET /validate` & `POST /validate` -> `validateSession` with custom response headers.
     - `POST /logout-all` -> `logoutAll`.
5. **End-to-End Verification**:
   - Write PowerShell test script `test_session_validation_e2e.ps1` covering:
     - Successful validation returning claims and headers.
     - Rejected validation on tampered/expired token.
     - Single logout invalidating `/validate`.
     - Multi-device login + `/logout-all` invalidating all active sessions at once.


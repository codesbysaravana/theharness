# Architectural Plan: Overload Rejection & Refresh Token Rotation with Replay Detection

---

## 1. Overview & Objectives

This plan addresses two critical production resilience and security requirements:
1. **Overload Rejection Fix**: Prevent `BLOCKING_EXECUTOR` from hijacking Netty's I/O `EventLoop` threads under heavy traffic.
2. **Atomic Session Management**: Eliminate multi-roundtrip Redis inconsistency during session creation.
3. **Refresh-Token Rotation with Replay Detection**: Implement single-use refresh tokens with family invalidation and an atomic grace period to handle concurrent requests from multiple browser tabs.

---

## 2. The Core Design Question: Two Tabs Concurrent Refresh

> **"If two tabs submit the same refresh credential together, what should each receive, and why?"**

### The Problem: False-Positive Replay Detection
Suppose Tab A and Tab B are open simultaneously in a user's browser. Both hold `RT_1`. When the access token expires, both tabs asynchronously call `POST /refresh` with `RT_1` within milliseconds of each other.
- If refresh token rotation is strictly single-use with zero tolerance:
  - Tab A arrives at $T=0$: Consumes `RT_1`, receives `(AT_2, RT_2)`.
  - Tab B arrives at $T=50\text{ms}$: Presents `RT_1`. The server says: *"This token has already been consumed! Stolen token detected!"* $\rightarrow$ Revokes the entire session and kicks the legitimate user out.
- This creates an unacceptable user experience where having two tabs open causes frequent logouts.

### The Solution: The Grace-Period State Machine (Idempotent Deduplication Window)
To separate a **legitimate network race condition (two tabs)** from an **actual replay attack (stolen credential)**, we introduce a **Grace Period ($T_{grace} = 10\text{ seconds}$)** upon rotation:

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: Token Issued
    ACTIVE --> CONSUMED: First Refresh (Tab A arrives)
    note right of CONSUMED
        Grace Period Window (10s)
        Stores: (new_rt_hash, new_at)
    end note
    CONSUMED --> CONSUMED: Concurrent Refresh (Tab B arrives <= 10s)
    CONSUMED --> REVOKED: Replay Attack (Attacker arrives > 10s)
    REVOKED --> [*]: Complete Session Revocation
```

### What Each Tab Receives:
1. **Tab A (First arrival at $T=0$):**
   - Presents `RT_1` (status: `ACTIVE`).
   - Server atomically:
     - Generates `(AT_2, RT_2)`.
     - Marks `RT_1` as `CONSUMED` with a 10-second TTL.
     - Caches `(AT_2, RT_2)` under `RT_1`'s consumed record.
     - Sets `RT_2` as `ACTIVE`.
   - **Tab A receives**: `HTTP 200 OK` with `(AT_2, RT_2)`.

2. **Tab B (Second arrival at $T=50\text{ms}$ with `RT_1`):**
   - Presents `RT_1` (status: `CONSUMED`, within 10s grace window).
   - Server recognizes this as a legitimate concurrent tab race.
   - **Tab B receives**: `HTTP 200 OK` with the **same** `(AT_2, RT_2)` (idempotent response).
   - Both tabs are now synchronized on `RT_2`. No session is revoked.

3. **Attacker / Malicious Replay (Arrival at $T > 10\text{s}$ with `RT_1`):**
   - Presents `RT_1` after the grace period has elapsed (or after `RT_1` has been purged from grace storage).
   - If an expired/consumed token outside the grace window is presented:
     - Server recognizes a **Token Replay Attack**.
     - Action: **Full Family Revocation**.
     - Server deletes the entire session `auth:sess:<sid>` and revokes all refresh tokens linked to this session family.
     - **Attacker receives**: `HTTP 401 Unauthorized` (`{"error": "Session revoked due to reuse violation"}`).
     - Any subsequent request by the legitimate user with `RT_2` will also fail, protecting them against hijacked session state.

---

## 3. Step 1: Overload Rejection Fix

### The Flaw with `CallerRunsPolicy`
In `AuthService.java`, `BLOCKING_EXECUTOR` is currently configured with:
```java
new ThreadPoolExecutor.CallerRunsPolicy()
```
- When traffic spikes and the 1,000-task queue fills up, `CallerRunsPolicy` executes the submitted task on the **calling thread**.
- In Netty, the calling thread is the `NioEventLoop` worker thread (`nioEventLoopGroup-X-Y`).
- As soon as Netty's I/O thread runs a 100ms Argon2 password hash or a slow JDBC query, **that Netty worker thread stops processing TCP I/O for hundreds of active connections**. The entire server stalls.

### The Fix
1. Change rejection policy to `AbortPolicy` (or custom rejection handler):
   ```java
   new ThreadPoolExecutor.AbortPolicy()
   ```
2. When the queue is full, `submit()` throws `RejectedExecutionException`.
3. In `AuthHandler.handleError`, catch `RejectedExecutionException`:
   - Return **`HTTP 503 Service Unavailable`** (or `429 Too Many Requests`).
   - Add header: `Retry-After: 5`.
   - Response body:
     ```json
     {"error": "Server is busy, please retry in a few seconds"}
     ```
4. **Benefit**: Netty I/O threads never block under load, and the server gracefully sheds load with controlled HTTP 503 responses.

---

## 4. Step 2: Atomic Redis Operations (Session Creation via Lua)

### Current Problem
Currently, `createSession` chains 4 individual async Lettuce commands:
1. `hset(sessionKey, ...)`
2. `expire(sessionKey, idleTTL)`
3. `sadd(userSessionsKey, sid)`
4. `expire(userSessionsKey, maxTTL)`

If the network blips or JVM restarts between steps 1 and 2, the session key in Redis will **never expire**, causing an orphaned memory leak.

### Solution: Single-Roundtrip Atomic Lua Script
We encapsulate session creation in a Redis Lua script executed via `redis.eval(...)`:

```lua
-- KEYS[1] = auth:sess:<sid>
-- KEYS[2] = auth:user:<userId>:sessions
-- ARGV[1] = sid, ARGV[2] = userId, ARGV[3] = createdAt, ARGV[4] = lastAccessedAt, ARGV[5] = absoluteExpiry, ARGV[6] = idleTTLSec, ARGV[7] = maxTTLSec

redis.call('HSET', KEYS[1], 
    'sid', ARGV[1],
    'userId', ARGV[2], 
    'createdAt', ARGV[3], 
    'lastAccessedAt', ARGV[4], 
    'absoluteExpiry', ARGV[5]
)
redis.call('EXPIRE', KEYS[1], ARGV[6])
redis.call('SADD', KEYS[2], ARGV[1])
redis.call('EXPIRE', KEYS[2], ARGV[7])
return 'OK'
```
- **Atomicity**: Executed in a single Redis transaction step; cannot fail halfway.
- **Performance**: 1 network roundtrip instead of 4.

---

## 5. Step 3: Refresh Token Data Model & Rotation Architecture

### Token Split
1. **Access Token (JWT)**:
   - Lifespan: Short (e.g., 15 minutes).
   - Contains: `userId`, `sid`, `exp`.
   - Usage: Passed in `Authorization: Bearer <token>` on protected routes (`/me`).
2. **Refresh Token (Opaque UUID string)**:
   - Lifespan: Long (e.g., 7 days).
   - Format: Cryptographically secure random UUID / string.
   - Stored in Redis (or hashed in Redis) linked to `sid`.
   - Usage: Passed only to `POST /refresh`.

### Redis Key Schema for Refresh Tokens
- **Session Hash**: `auth:sess:<sid>`
  - Fields: `userId`, `createdAt`, `lastAccessedAt`, `absoluteExpiry`, `currentRt`
- **Active Refresh Token Key**: `auth:rt:<rt>`
  - Fields: `sid`, `userId`, `status: ACTIVE`
  - TTL: 7 days.
- **Grace-Period Consumed Token Key**: `auth:rt_consumed:<old_rt>`
  - Fields: `sid`, `newRt`, `newAt`
  - TTL: **10 seconds** (auto-evicted after grace window).

### Atomic Rotation via Lua Script (`rotate_refresh_token.lua`)
When `POST /refresh` is called with `old_rt`:
```lua
-- KEYS[1] = auth:rt:<old_rt>
-- KEYS[2] = auth:rt_consumed:<old_rt>
-- KEYS[3] = auth:rt:<new_rt>
-- KEYS[4] = auth:sess:<sid>
-- ARGV[1] = new_rt, ARGV[2] = new_at, ARGV[3] = rtTTL, ARGV[4] = graceTTL (10s)

-- Case 1: Is old_rt in the 10-second Grace Window (Two-Tab Race)?
local consumed = redis.call('HGETALL', KEYS[2])
if #consumed > 0 then
    -- Return cached pair for idempotent recovery
    return {'GRACE', consumed}
end

-- Case 2: Is old_rt ACTIVE?
local active = redis.call('HGETALL', KEYS[1])
if #active == 0 then
    -- Token is neither active nor in grace period -> REPLAY ATTACK!
    return {'REVOKED'}
end

-- Case 3: Legitimate first-time rotation
-- 1. Delete active old_rt
redis.call('DEL', KEYS[1])
-- 2. Store old_rt in consumed grace storage for 10s
redis.call('HSET', KEYS[2], 'newRt', ARGV[1], 'newAt', ARGV[2])
redis.call('EXPIRE', KEYS[2], ARGV[4])
-- 3. Register new_rt as ACTIVE
redis.call('HSET', KEYS[3], 'sid', active[2], 'userId', active[4], 'status', 'ACTIVE')
redis.call('EXPIRE', KEYS[3], ARGV[3])
-- 4. Update session currentRt
redis.call('HSET', KEYS[4], 'currentRt', ARGV[1])

return {'ROTATED'}
```

---

## 6. Implementation Plan & Milestones

### Phase 1: Overload Rejection Fix
- [ ] In `AuthService.java`: Replace `CallerRunsPolicy` with `new ThreadPoolExecutor.AbortPolicy()`.
- [ ] In `AuthHandler.java`: Update `handleError` to catch `RejectedExecutionException`.
- [ ] Send `HttpResponseStatus.SERVICE_UNAVAILABLE` (503) with header `Retry-After: 5` and clean JSON message.

### Phase 2: Atomic Session Operations
- [ ] Create Lua script for `createSession` in `RedisSessionRepository.java`.
- [ ] Update `RedisSessionRepository.createSession` to use `redis.eval` for 1-roundtrip atomic execution.

### Phase 3: Refresh Token Storage & Rotation Logic
- [ ] Define `RefreshToken` records / DTOs (`RefreshRequest`, `TokenPairResponse`).
- [ ] Implement `rotateRefreshToken(String presentedRt)` using the grace-period Lua script.
- [ ] Handle replay detection: If `REVOKED` returned by Lua, execute `sessionRepository.deleteSession(sid)` to revoke the entire session family.

### Phase 4: Netty HTTP Routing
- [ ] Add `POST /refresh` endpoint in `AuthHandler.java`.
- [ ] Wire `/refresh` to `authService.refreshTokens(...)`.
- [ ] Adjust `/signup` and `/login` to return both `accessToken` (short-lived, 15 min) and `refreshToken` (long-lived, 7 days).

### Phase 5: Verification & Load Testing
- [ ] Test standard single-use rotation (`RT_1` $\rightarrow$ `RT_2`).
- [ ] Test concurrent two-tab refresh (submitting `RT_1` in parallel) $\rightarrow$ verify both get valid token pair without logout.
- [ ] Test replay attack (submitting `RT_1` after 10s) $\rightarrow$ verify session is completely revoked and subsequent `/me` calls fail with 401.

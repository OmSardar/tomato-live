# Algorithm 07 — Optional Bonus Algorithms, Complexity Matrix & Walkthrough

> **Status:** Phase 09 specification. Bonus features (`B1` Batching, `B2` Surge-Aware Assignment, `B3` Rate Limiting) remain **optional and disabled behind feature flags** until all mandatory requirements (`M1`–`M7`) pass verification.

Covers **Tasks 9.17, 9.18, 9.19**, **Section 26 (Consolidated Complexity Analysis)**, and **Section 27 (Technical Walkthrough Preparation)**.

---

## 1. Task 9.17 — Bonus `B3`: Token Bucket Rate Limiting

### Algorithm & Formula
```text
elapsedSeconds = max(0, (nowMs - lastRefillMs) / 1000.0)
newTokens      = min(capacity, tokens + elapsedSeconds * refillRatePerSec)
if newTokens >= 1.0:
    allow; store (newTokens - 1.0, nowMs)
else:
    deny (HTTP 429 RATE_LIMIT_EXCEEDED);
    retryAfterSec = ceil((1.0 - newTokens) / refillRatePerSec)
```

### Atomic Redis Lua Script (`ratelimit:user:{id}` or `ratelimit:ip:{addr}`)
```lua
-- KEYS[1] = bucket hash key
-- ARGV[1] = capacity, ARGV[2] = refillRatePerSec, ARGV[3] = nowMs
local data = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(data[1]) or tonumber(ARGV[1])
local lastTs = tonumber(data[2]) or tonumber(ARGV[3])
local elapsed = math.max(0, (tonumber(ARGV[3]) - lastTs) / 1000.0)
local refill = math.min(tonumber(ARGV[1]), tokens + elapsed * tonumber(ARGV[2]))
local allowed = 0
local retryAfterMs = 0
if refill >= 1.0 then
    refill = refill - 1.0
    allowed = 1
else
    retryAfterMs = math.ceil(((1.0 - refill) / tonumber(ARGV[2])) * 1000.0)
end
local ttlSec = math.max(1, math.ceil(tonumber(ARGV[1]) / tonumber(ARGV[2]) * 2))
redis.call('HSET', KEYS[1], 'tokens', refill, 'ts', ARGV[3])
redis.call('EXPIRE', KEYS[1], ttlSec)
return { allowed, retryAfterMs }
```

- **Evaluation safety:** Do **not** enable aggressive global IP limits that could block competition evaluation (`300 orders / 120 s` + `100 riders` from one runner IP!). Prefer per-user identity buckets (`ratelimit:user:{id}`) and generous configurable defaults, disabled or tuned high for `EVAL_ENABLED=true`.
- **Redis failure policy:** Fail **open** with warning log for read/location endpoints (so Redis blips don't blackout tracking), or configurable fail-closed for sensitive endpoints.
- **Proposed limits (unbenchmarked):** Orders `10 req/min` (burst `20`) per customer; Location `1 req/s` (burst `5`) per rider; AI Support `6 req/min` per customer.

---

## 2. Task 9.18 — Bonus `B1`: Two-Order Route-Aware Batching *(Feature Flag Off)*

- **Scope:** Initially batches at most `2` `READY` orders from the **same restaurant** onto one rider with available capacity (`active_orders < capacity`). Each order **retains its own independent `delivery_assignments` row, lifecycle, tracking stream, and capacity slot** (ordinary capacity management != route-aware batching!).
- **Route comparison:**
  ```text
  Route 1 = R -> A -> B : dist(R, A) + dist(A, B)
  Route 2 = R -> B -> A : dist(R, B) + dist(B, A)
  Choose argmin(Route 1, Route 2) if feasible!
  ```
- **Feasibility checks:**
  1. Same `restaurant_id`, both `READY` & unassigned.
  2. Rider enabled, online, `active_orders + 2 <= capacity`.
  3. Second customer's detour ratio within `maxDetourPercent` (e.g., `30%`), **guarding zero direct distance** (`if directKm <= 1e-6: detour = (totalKm > 1e-6) ? +INF : 0.0`)!
  4. Both orders satisfy delivery deadline compatibility.
- **Python-Verified Dry Run:** `R=(22.5726,88.3639)`, `A=(22.5800,88.3700)`, `B=(22.5840,88.3610)`:
  - `d(R,A) = 1.034 km`, `d(R,B) = 1.302 km`, `d(A,B) = 1.026 km`.
  - `Route 1 (R→A→B) = 2.060 km` (Customer B waits `2.060` vs direct `1.302` → **`+58.2%` detour**).
  - `Route 2 (R→B→A) = 2.328 km` (Customer A waits `2.328` vs direct `1.034` → **`+125.1%` detour**).
  - Shortest is `Route 1 (2.060 km)`; **if `maxDetourPercent = 30%`, batching is rejected** and orders dispatch independently!

---

## 3. Task 9.19 — Bonus `B2`: Surge-Aware Rider Assignment *(Feature Flag Off)*

- **Formula (zero-slot safe!):**
  ```text
  surgeRatio = waitingOrders / max(availableSlots, 1)
  ```
- **Zone definition:** Coarse grid cell / geohash prefix (e.g., `~2–3 km` cells) aggregating `READY` unassigned orders (`waitingOrders`) and fresh online riders' `SUM(capacity - active_orders)` (`availableSlots`).
- **Shortage classification & response (never overrides mandatory nearest-eligible selection!):**

| `waitingOrders` | `availableSlots` | `surgeRatio` | Classification | Optional Action |
|---:|---:|---:|---|---|
| `0` | `10` | `0.00` | Normal | Base `5 km` radius |
| `5` | `10` | `0.50` | Normal | Base `5 km` radius |
| `10` | `10` | `1.00` | Balanced | Monitor |
| `20` | `5` | `4.00` | High shortage | Expand search radius (e.g., `8 km`), slightly faster retry |
| `8` | `0` | `8.00` | Critical shortage (0-slot safe!) | Expand to max radius (`10 km`), emit zone shortage metric |

---

## 4. Section 26 — Consolidated Complexity Analysis

**Variables:** `M` = riders in `riders:geo`, `C` = geo candidates returned, `R` = riders table rows, `k` = order items, `b` = payload bytes, `S` = SSE subscribers for one order, `P` = in-flight `PROCESSING` jobs, `L` = batch limit, `n` = raw webhook body bytes, `Z` = zones.

| Algorithm | In-Memory Algorithmic Time | Auxiliary Space | Separate DB / Redis / Network Cost |
|---|---|---|---|
| Geospatial candidate filtering (`HashSet`/`HashMap`) | `O(C)` | `O(C)` | Redis `GEOSEARCH`: `O(C + log M)` + `ZMSCORE`: `O(C)` |
| Local distance sorting + tie-break | `O(C log C)` *(min: `O(C)`)* | `O(C)` | None |
| Rider freshness validation (`isOnline`) | `O(C)` | `O(1)` per rider | Included in batched `ZMSCORE` |
| Capacity validation (batch load + trigger) | `O(C)` | `O(C)` | PG batched `ANY(:ids)` + lock contention on `riders` |
| Order state transition (`EnumMap`/`EnumSet`) | `O(1)` | `O(1)` | PG `orders FOR UPDATE` lock wait |
| Exponential backoff calculation | `O(1)` | `O(1)` | None |
| Canonical request fingerprint (SHA-256) | `O(k log k + b)` | `O(b)` | PG unique index lock on `idempotency_records` |
| Payment HMAC-SHA256 verification | `O(n)` | `O(1)` | PG `payment_events PK` + `orders`/`payments` locks |
| Haversine distance | `O(1)` | `O(1)` | None |
| Dynamic ETA calculation | `O(1)` | `O(1)` | Reads Redis coords if not already supplied |
| SSE event distribution | `O(S)` per order | `O(totalStreams)` | Network write latency per client |
| AI delay classification (`DelayClassifier`) | `O(1)` | `O(1)` | Bounded `<= 3` tool DB reads + external LLM HTTP latency |
| Token bucket rate limit | `O(1)` | `O(1)` per bucket | Single Redis Lua round trip |
| Two-order route comparison (`R→A→B` vs `R→B→A`) | `O(1)` | `O(1)` | PG read of candidate pair |
| Surge ratio calculation (per zone) | `O(1)` *(all zones: `O(Z)`)* | `O(Z)` | Batched zone aggregation query |

> **Important:** Database operations are **never** described as `O(1)` merely because they execute a constant number of SQL statements; B-tree lookup (`O(log N)`), sequential scan, and lock wait contention dominate real latency.

---

## 5. Section 27 — Technical Walkthrough Preparation (15 Questions)

1. **How do you prevent double assignment?** Three layers: lock `orders FOR UPDATE` first in acceptance so races serialize, recheck zero active assignments after locking, and back it with PostgreSQL partial unique index `uq_active_order` (`WHERE ended_at IS NULL`).
2. **What happens when a rider accepts after 30 seconds?** Even if the expiration sweeper hasn't run or the request arrived at `29 s` and waited on a lock until `31 s`, acceptance evaluates `clock_timestamp() < expires_at` *after* acquiring locks (plus `V4` `CHECK (accepted_at < expires_at)`), rolling back with `409 OFFER_EXPIRED`.
3. **How do location writes scale?** `5 s` updates hit Redis (`riders:geo` + `riders:last_seen` via atomic Lua) instead of PostgreSQL WAL — shielding relational IOPS and keeping city-peak memory around `~5 MB` for `10,000` riders (Phase 03 estimate; unbenchmarked).
4. **Why not use Java `synchronized`?** JVM locks protect only one process — they fail across multiple app instances and restarts, whereas PostgreSQL row locks, unique indexes, and triggers remain correct everywhere.
5. **How is rider capacity protected?** Exclusively by the `V5` `assignment_load` trigger on `delivery_assignments` (`UPDATE riders SET active_orders = active_orders + 1 ... WHERE enabled AND active_orders < capacity`, raising `P7001` on overflow) plus `CHECK (active_orders BETWEEN 0 AND capacity)`. Java never modifies `active_orders`.
6. **What happens when all riders are busy?** Dispatch does not drop or strand the `READY` order — it clears claim fields, sets `dispatch_jobs.status = 'PENDING'`, and schedules `available_at` with bounded exponential backoff (`1s → 2s → 4s → 8s → 10s`).
7. **Why should dispatch workers not wait for 30 seconds?** Blocking a worker slot during offer TTL wastes concurrency (`~750` threads at `25 attempts/s` vs `4` slots). Creating the offer commits immediately; a separate lightweight expiration sweeper handles timeouts.
8. **How are abandoned jobs recovered?** `dispatch_jobs` rows carry `claimed_at`, `claim_expires_at` (`15 s` lease), and `claim_token`. A recovery sweep scans `ix_recovery` (`FOR UPDATE SKIP LOCKED`) and resets expired `PROCESSING` jobs to `PENDING` with cleared claim columns.
9. **What prevents stale workers from creating offers?** Claim-token fencing inside `TX-2b`: updating `dispatch_jobs` to `COMPLETED` checks `claim_token = :token AND status = 'PROCESSING' AND claim_expires_at > clock_timestamp()` in the **same** TX as `INSERT delivery_offers`. Zero rows matched rolls back the offer insert too.
10. **Why is PostgreSQL the authoritative source?** Only PostgreSQL provides ACID transactions, composite FKs, partial unique indexes, `CHECK` constraints, `FOR UPDATE SKIP LOCKED`, and trigger-enforced capacity needed for zero-violation invariants (`INV-01`–`INV-12`).
11. **Why is Redis used for geographical discovery?** `GEOSEARCH` ranks nearby riders in memory without write-amplifying PostgreSQL with `5 s` location pings; confirmed eligibility/capacity is always rechecked in PostgreSQL before offering/assigning.
12. **How do you prevent duplicate order creation?** Claim-before-order via `INSERT INTO idempotency_records ... ON CONFLICT (customer_id, idempotency_key) DO NOTHING` with a `V2` deferred FK, canonical SHA-256 request fingerprint check, and atomic storage of the original `201` response.
13. **How do you prevent duplicate payment processing?** Raw-body HMAC-SHA256 verification first, then atomic `INSERT INTO payment_events (provider, event_id) ... ON CONFLICT DO NOTHING` (`200` idempotent replay for same hash, `409` for conflicting hash) plus conditional `UPDATE payments WHERE status <> 'SUCCEEDED'`.
14. **How does live tracking calculate ETA?** On fresh `5 s` Redis location updates for actively assigned orders, `HaversineEtaCalculator` scales straight-line leg distance by `roadFactor = 1.3` at `25 km/h` (adding `120 s` pickup buffer before pickup) and pushes `eta_seconds` via SSE; missing/stale locations return `null`, never fabricated values.
15. **How does AI support avoid hallucinations?** Backend verifies ownership before calling the LLM, restricts access to 5 allowlisted read-only tools bound to the authorized `order_id`, derives `DelayReason` deterministically (`DelayClassifier`), checks claims via `GroundingValidator`, and returns verified template fallbacks on timeout or failure.

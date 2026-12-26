# Redis Data Model — Tomato Live

> **Status:** Phase 07 design completed locally (`ADR-003`). Live Redis `7.4-alpine` CLI execution is currently **BLOCKED** locally because Docker Desktop daemon is stopped and `redis-cli` is not installed.

## 1. Keyspace Overview

Redis `7.4` stores **ephemeral, high-churn operational data only** — never authoritative rider capacity, order state, payment state, or confirmed assignments.

| Key Pattern | Redis Structure | Purpose | Status |
|---|---|---|---|
| `riders:geo` | Geospatial Sorted Set (`ZSET` / geohash) | Latest coordinates of online riders (member = rider `UUID`) | **Core (`M3`, `M4`)** |
| `riders:last_seen` | Sorted Set (`ZSET`, score = epoch ms) | Trusted server-side timestamp of last accepted ping (member = rider `UUID`) | **Core (`M3`, `BR-10`)** |
| `ratelimit:user:{id}` | String counter + `TTL` | Optional per-user rate limiting | Optional (`B3`) |
| `ratelimit:ip:{address}` | String counter + `TTL` | Optional per-IP rate limiting | Optional (`B3`) |
| `tracking:{orderId}` | Pub/Sub channel | Optional future multi-instance tracking fan-out *(NOT a durable queue!)* | Future (`ADR-006`) |

> **Never** set `EXPIRE` on the shared `riders:geo` or `riders:last_seen` keys to drop a single stale rider — that would wipe every online rider simultaneously!

---

## 2. Geospatial Operations & Coordinate Rules

**Critical argument order:** Redis GEO expects **`Longitude, Latitude, Member`** (opposite of common `(lat, lon)` conventions).

```redis
-- Record rider location (longitude 88.3639, latitude 22.5726)
GEOADD riders:geo 88.3639 22.5726 00000000-0000-0000-0000-000000000101

-- Retrieve coordinates
GEOPOS riders:geo 00000000-0000-0000-0000-000000000101

-- Find nearest candidate riders within 5 km, sorted ascending with distance
GEOSEARCH riders:geo FROMLONLAT 88.3639 22.5726 BYRADIUS 5 KM ASC WITHDIST
```

### Coordinate Range Reconciliation (API vs. PostgreSQL vs. Redis GEO)
- **WGS84 / PostgreSQL `CHECK`:** latitude `[-90, 90]`, longitude `[-180, 180]` (rejects `NaN`, `Infinity`, `-Infinity`).
- **Redis GEO (Web Mercator / EPSG:900913):** latitude **`[-85.05112878, 85.05112878]`**, longitude `[-180, 180]`.
- **Reconciliation:** `CoordinateValidator` rejects polar latitudes (`|lat| > 85.05112878`) and non-finite numbers on rider location ingestion and restaurant/delivery coordinates participating in `GEOSEARCH`.

---

## 3. Rider Freshness Threshold & Race-Safe Updates

Store trusted **server-side** timestamps in epoch milliseconds (never trust client-supplied device clocks for offline detection).

```text
Age    = ServerNowMs - LastSeenMs
Online = Age < 60000   (strictly less than 60 seconds; BR-10, BR-11)
```

| Last Update Age | Expected State | Dispatch Eligibility |
|---:|---|---|
| `5 seconds` (`5,000 ms`) | **Online** | Eligible (if enabled & capacity available) |
| `59 seconds` (`59,000 ms`) | **Online** | Eligible |
| `60 seconds` (`60,000 ms`) | **Offline** | **Excluded** from new offers |
| `61 seconds` (`61,000 ms`) | **Offline** | **Excluded** |
| `120 seconds` (`120,000 ms`) | **Offline** | **Excluded** |

### Atomic Location Update (Reject Out-of-Order Older Pings)
Coordinate (`riders:geo`) and timestamp (`riders:last_seen`) must update atomically via a Lua script (using Redis server `TIME` or server-assigned monotonic ms) so:
1. A partial failure never writes coordinates without a freshness timestamp (or vice versa).
2. An older delayed ping (`incoming_ts < current_last_seen`) **cannot** overwrite a newer accepted location.

```lua
-- Concept (executed atomically on Redis server; NOT implemented in Java yet)
-- KEYS[1] = riders:geo, KEYS[2] = riders:last_seen
-- ARGV[1] = lon, ARGV[2] = lat, ARGV[3] = riderId, ARGV[4] = serverNowMs
local prev = redis.call('ZSCORE', KEYS[2], ARGV[3])
if prev and tonumber(prev) > tonumber(ARGV[4]) then
    return 0  -- Reject stale out-of-order update
end
redis.call('GEOADD', KEYS[1], ARGV[1], ARGV[2], ARGV[3])
redis.call('ZADD', KEYS[2], ARGV[4], ARGV[3])
return 1
```

### Race-Safe Stale Rider Cleanup
Never run `ZRANGEBYSCORE` followed by blind `ZREM` outside a script — a fresh ping arriving between the two commands would be deleted! Recheck `ZSCORE` atomically inside Lua before deleting from both sets:

```lua
-- KEYS[1] = riders:geo, KEYS[2] = riders:last_seen
-- ARGV[1] = riderId, ARGV[2] = cutoffMs (nowMs - 60000)
local ts = redis.call('ZSCORE', KEYS[2], ARGV[1])
if ts and tonumber(ts) <= tonumber(ARGV[2]) then
    redis.call('ZREM', KEYS[1], ARGV[1])
    redis.call('ZREM', KEYS[2], ARGV[1])
    return 1
end
return 0
```

---

## 4. Failure & Recovery Semantics

- **Redis unavailable:** `LocationService` reports `503 SERVICE_UNAVAILABLE`. `DispatchWorker` catches the transient failure and reschedules `dispatch_jobs` back to `PENDING` with backoff (job is **not** lost). Authoritative PostgreSQL `riders.active_orders` and assignments remain untouched.
- **Redis restart / data loss:** Riders appear offline until they submit fresh 5-second location pings, which repopulate `riders:geo` and `riders:last_seen`. Zero confirmed assignments or capacities are lost.
- **Optional `tracking:{orderId}` Pub/Sub:** Fire-and-forget only — never used as a durable queue. Reconnecting SSE clients recover full state from PostgreSQL + Redis `snapshot`.

---

## 5. Verification Commands *(PENDING Live Redis `7.4-alpine`)*

```powershell
docker compose -f compose.phase07.yaml exec redis redis-cli PING
docker compose -f compose.phase07.yaml exec redis redis-cli GEOADD riders:geo 88.3639 22.5726 rider-test-1
docker compose -f compose.phase07.yaml exec redis redis-cli GEOPOS riders:geo rider-test-1
docker compose -f compose.phase07.yaml exec redis redis-cli GEOSEARCH riders:geo FROMLONLAT 88.3639 22.5726 BYRADIUS 5 KM ASC WITHDIST
docker compose -f compose.phase07.yaml exec redis redis-cli ZADD riders:last_seen 1700000000000 rider-test-1
docker compose -f compose.phase07.yaml exec redis redis-cli ZSCORE riders:last_seen rider-test-1
# Clean up synthetic test member afterward:
docker compose -f compose.phase07.yaml exec redis redis-cli ZREM riders:geo rider-test-1
docker compose -f compose.phase07.yaml exec redis redis-cli ZREM riders:last_seen rider-test-1
```

Memory sizing estimates from Phase 03 (`~500 B/rider`, `~5 MB` for `10,000` riders) remain unbenchmarked; inspect post-load with `INFO memory` and `MEMORY USAGE riders:geo`.

# Algorithm 01 — Dispatch, Nearest Eligible Rider Selection & Reassignment

> **Status:** Phase 09 implementation-ready specification (no Java code implemented yet). Aligned with `V1`–`V6` SQL migrations, `ADR-003`, `ADR-004`, `ADR-005`, `ADR-015`, and Phase 08 API contracts (`API-04`, `API-06`, `API-07`, `API-08`).

Covers **Tasks 9.1, 9.2, 9.3, 9.4, 9.7, and 9.8**.

---

## 1. Objective

Select the nearest currently eligible rider for a `READY` order outside the HTTP request lifecycle, dispatch work durably via PostgreSQL `dispatch_jobs`, issue time-limited `30 s` delivery offers without prematurely consuming rider capacity, expire timed-out offers safely, and reschedule unfinished orders using bounded exponential backoff.

## 2. Inputs, Outputs & Preconditions

- **Inputs:** `dispatch_jobs` row (`id`, `order_id`, `attempt_count`, `claim_token`, `claim_expires_at`), restaurant coordinates (`restaurants.latitude`, `restaurants.longitude`), configurable parameters:

| Parameter | Proposed Initial Value | Notes |
|---|---:|---|
| Worker concurrency | `4` slots | Matches Phase 03 capacity analysis |
| Queue polling interval | `250 ms` | Short idle sleep outside any DB TX |
| Maximum claim batch | `4` | Never exceed free execution slots |
| Worker claim lease | `15 seconds` | Preliminary assumption (distinct from `30 s` offer TTL) |
| Offer validity | `30 seconds` | Enforced by `V4` `CHECK (expires_at = created_at + 30s)` |
| Location update interval | `5 seconds` | `BR-10` hot path |
| Offline threshold | `60 seconds` (`60000 ms`) | Strictly `< 60000 ms` online |
| Search radius (initial) | `5 km` | Configurable; optional expansion on retry |
| Candidate cooldown window | `60 seconds` | Prevents immediate re-offer to timed-out rider without permanent blacklisting |
| Initial retry delay (`baseDelay`) | `1 second` | Exponential backoff base |
| Maximum retry delay (`maxDelay`) | `10 seconds` | Upper cap before jitter clamp |

- **Outputs:** Either (a) one persisted `delivery_offers` row (`PENDING`, `expires_at = created_at + 30s`) with `dispatch_jobs.status = 'COMPLETED'`, (b) rescheduled `dispatch_jobs.status = 'PENDING'` with cleared claim fields and future `available_at`, or (c) `dispatch_jobs.status = 'CANCELLED'` / `'FAILED'`.
- **Preconditions:** Order was transitioned `ACCEPTED → READY` and a `dispatch_jobs` row was inserted atomically in the same PostgreSQL transaction (`V4`, `uq_live_job`).

## 3. Business Rules & Eligibility Formula

```text
Eligible(rider, order) =
    rider.enabled == true
    AND online(rider, serverNowMs)         // 0 <= serverNowMs - lastSeenMs < 60000
    AND rider.active_orders < rider.capacity
    AND distanceMeters(rider, restaurant) <= searchRadiusMeters
    AND rider.id NOT IN attemptedRidersInCurrentRound(order.id, cooldownCutoff)
```

- Redis provides **discovery evidence** (`riders:geo`, `riders:last_seen`), never authoritative capacity or assignment integrity.
- **No `COUNT ANY`:** Never pass `ANY` to Redis `GEOSEARCH`, because `ANY` stops after finding arbitrary matches and breaks nearest-rider ordering.
- **Deterministic tie-breaking:** Order by `distanceMeters ASC`, then `riderId.compareTo(...) ASC` (UUID lexicographic tie-break).
- **Bounded candidate pagination:** Start with `COUNT 50` sorted `ASC` at `searchRadius = 5 km`. If all `50` returned riders are ineligible (offline/full/attempted) and the returned count equals the batch limit (`50`), increase `COUNT` (e.g., `200` → unbounded within radius) or expand radius up to `maxRadiusKm` (e.g., `10 km`) before declaring temporary unavailability.

## 4. Data Structures

- `HashSet<UUID> attemptedIds`: riders already offered for `order_id` since `cooldownCutoff` (O(1) lookup).
- `HashMap<UUID, Long> lastSeenByRider`: batched `ZMSCORE` results from Redis `riders:last_seen`.
- `HashMap<UUID, RiderEligibility> riderMetaById`: batched PostgreSQL query results (`id`, `enabled`, `capacity`, `active_orders`) — **eliminates N+1 queries**.
- `List<GeoCandidate>`: sorted `GEOSEARCH` candidates `(UUID riderId, double distanceMeters)`.

## 5. Task 9.1 & 9.2 — Nearest Eligible Rider Selection & Availability

### Redis Commands (Discovery & Atomic Location Update)
```redis
-- Atomic location + freshness update via Lua (rejects out-of-order older pings)
-- KEYS[1] = riders:geo, KEYS[2] = riders:last_seen
-- ARGV[1] = lon, ARGV[2] = lat, ARGV[3] = riderId, ARGV[4] = serverNowMs
-- NOTE: lon BEFORE lat! lat must satisfy [-85.05112878, 85.05112878].
GEOADD riders:geo 88.3639 22.5726 <rider-uuid>
ZADD   riders:last_seen <server-now-ms> <rider-uuid>

-- Distance-ordered discovery (NO COUNT ANY!)
GEOSEARCH riders:geo FROMLONLAT 88.3639 22.5726 BYRADIUS 5 KM ASC WITHDIST COUNT 50

-- Batched freshness lookup (single round trip)
ZMSCORE riders:last_seen <id1> <id2> ... <idN>
```

**Why periodic stale-rider cleanup alone is insufficient:** A background sweep deleting stale members runs intermittently; between sweeps, a rider silent for `61 s` still sits in `riders:geo`. Dispatch **must independently validate** `0 <= serverNowMs - lastSeenMs < 60000` on every selection pass. Future timestamps (`lastSeenMs > serverNowMs + 2000` skew guard) and missing timestamps (`null`) are treated as **offline/invalid**.

### Batched PostgreSQL Queries (No N+1)
```sql
-- 1. Load rider eligibility metadata in one batched query
SELECT id, enabled, capacity, active_orders
FROM riders
WHERE id = ANY(:candidateIds::uuid[]);

-- 2. Load attempted riders within current dispatch cooldown window (zero extra table needed!)
SELECT DISTINCT rider_id
FROM delivery_offers
WHERE order_id = :orderId
  AND created_at >= :cooldownCutoff;
```

### Pseudocode
```text
function findNearestEligible(orderId, restLat, restLng, radiusKm, serverNowMs, cooldownCutoff):
    attempted = loadAttemptedRiderIds(orderId, cooldownCutoff)    // HashSet<UUID>
    for count in [50, 200, UNBOUNDED]:
        candidates = redisGeoSearchAsc(restLng, restLat, radiusKm, count)
        if candidates is empty: return EMPTY
        lastSeenMap = redisBatchZmscore(candidates.ids)           // HashMap<UUID, Long>
        freshIds = [c.id for c in candidates
                    if c.id not in attempted
                    and isFreshOnline(lastSeenMap.get(c.id), serverNowMs)]
        if freshIds is not empty:
            metaMap = pgBatchLoadRiders(freshIds)                 // HashMap<UUID, RiderMeta>
            eligible = [c for c in candidates
                        if c.id in metaMap
                        and metaMap[c.id].enabled
                        and metaMap[c.id].activeOrders < metaMap[c.id].capacity]
            if eligible is not empty:
                sort eligible by (distanceMeters ASC, riderId ASC)
                return eligible[0]
        if candidates.size < count or count == UNBOUNDED:
            break
    return EMPTY
```

### Java 21 Reference Implementation
```java
public record GeoCandidate(UUID riderId, double distanceMeters) {}
public record RiderMeta(UUID id, boolean enabled, int capacity, int activeOrders) {
    boolean hasCapacity() { return enabled && activeOrders < capacity; }
}

static boolean isOnline(Long lastSeenMs, long serverNowMs) {
    if (lastSeenMs == null) return false;
    long ageMs = serverNowMs - lastSeenMs;
    // Reject future timestamps (> 0 ms beyond tiny tolerated skew) and >= 60 s staleness.
    return ageMs >= 0 && ageMs < 60_000L;
}

Optional<GeoCandidate> selectNearest(
        List<GeoCandidate> geoSorted,
        Map<UUID, Long> lastSeenByRider,
        Map<UUID, RiderMeta> metaByRider,
        Set<UUID> attemptedInRound,
        long serverNowMs) {
    return geoSorted.stream()
        .filter(c -> !attemptedInRound.contains(c.riderId()))
        .filter(c -> isOnline(lastSeenByRider.get(c.riderId()), serverNowMs))
        .filter(c -> {
            RiderMeta meta = metaByRider.get(c.riderId());
            return meta != null && meta.hasCapacity();
        })
        .min(Comparator.comparingDouble(GeoCandidate::distanceMeters)
                       .thenComparing(GeoCandidate::riderId));
}
```

### Numerical Dry Run (Selection)
Restaurant at `(22.5726, 88.3639)`, `serverNowMs = 1_798_099_200_000`, `cooldownCutoff = -60s`:

| Rider | Distance | `last_seen` age | `enabled` | `active / cap` | Attempted? | Decision |
|---|---:|---:|---|---|---|
| `R-01` | `400 m` | `3 s` | `true` | `2 / 2` | No | **Excluded** (capacity full) |
| `R-02` | `650 m` | `60 s` | `true` | `0 / 2` | No | **Excluded** (exact offline boundary `age == 60000`) |
| `R-03` | `800 m` | `4 s` | `true` | `1 / 2` | **Yes** | **Excluded** (timed out 25 s ago in current round) |
| `R-04` | `1,150 m` | `5 s` | `false` | `0 / 2` | No | **Excluded** (disabled) |
| `R-05` | `1,400 m` | `12 s` | `true` | `1 / 2` | No | **Selected** (nearest eligible) |
| `R-06` | `1,400 m` | `8 s` | `true` | `0 / 2` | No | Tie on distance; loses on `UUID` (`R-05 < R-06`) |

*Flowchart:* See [01-rider-selection.drawio](../../diagrams/algorithms/01-rider-selection.drawio).

---

## 6. Task 9.3 — Asynchronous Dispatch Queue (`dispatch_jobs`)

### Producer (`TX-1`, HTTP `POST /api/orders/{id}/status` with `{"status":"READY"}`)
1. Lock `orders` (`FOR UPDATE`), verify restaurant ownership and `ACCEPTED → READY`.
2. Update `orders.status = 'READY'`, `ready_at = clock_timestamp()`, insert `order_status_history`.
3. Insert `dispatch_jobs (order_id, status='PENDING', available_at=clock_timestamp())` **in the same transaction** (`uq_live_job` prevents duplicate live jobs).
4. Commit and return `200 OK` immediately — zero Redis calls or rider waits on HTTP thread.

### Consumer Claim (`TX-2a`, short TX, bounded by free worker slots)
```sql
WITH available_jobs AS (
    SELECT id
    FROM dispatch_jobs
    WHERE status = 'PENDING'
      AND available_at <= clock_timestamp()
    ORDER BY available_at, id
    LIMIT :freeSlots   -- max 4; never claim more than free executor slots
    FOR UPDATE SKIP LOCKED
)
UPDATE dispatch_jobs AS jobs
SET status           = 'PROCESSING',
    claimed_at       = clock_timestamp(),
    claim_expires_at = clock_timestamp() + INTERVAL '15 seconds',
    claim_token      = gen_random_uuid(),
    attempt_count    = attempt_count + 1,
    updated_at       = clock_timestamp()
FROM available_jobs
WHERE jobs.id = available_jobs.id
RETURNING jobs.*;
```
*Supported by partial index `ix_queue` (`available_at, id WHERE status = 'PENDING'`).*

---

## 7. Task 9.4 — Transactional Delivery Offer Generation (`TX-2b`)

1. Run `findNearestEligible(...)` **outside any DB transaction** (zero locks held during Redis I/O).
2. Open short `TX-2b`:
   - Lock `orders` (`FOR UPDATE`), then `dispatch_jobs` (`FOR UPDATE`). *(Global order: `Order → Offer → Rider → Assignment → DispatchJob`.)*
   - Verify `orders.status == 'READY'` and no active assignment (`delivery_assignments.ended_at IS NULL`). If cancelled/assigned → cancel job (guarded by `claim_token`), commit.
   - Verify no existing `PENDING` offer (`uq_pending_offer`). If one exists → complete job (guarded by `claim_token`), commit.
   - If a candidate was selected, re-lock `riders` (`FOR UPDATE` or check inside same TX): confirm `enabled && active_orders < capacity`.
   - Compute `attempt_number = COALESCE(MAX(attempt_number), 0) + 1` for `order_id`.
   - Insert `delivery_offers` (`status = 'PENDING'`, `created_at` & `expires_at` via `statement_timestamp()` defaults → **exact `30 s` TTL**). **Does NOT consume rider capacity!**
   - Execute guarded completion:
     ```sql
     UPDATE dispatch_jobs
     SET status = 'COMPLETED', updated_at = clock_timestamp()
     WHERE id = :jobId
       AND status = 'PROCESSING'
       AND claim_token = :claimToken
       AND claim_expires_at > clock_timestamp();
     ```
   - **If `rowsUpdated == 0`:** throw `StaleClaimException` → **rolls back the entire `TX-2b`**, including the newly inserted `delivery_offers` row!
3. If no eligible candidate exists (or Redis transiently failed), execute guarded reschedule back to `PENDING` **clearing `claimed_at = NULL`, `claim_token = NULL`, `claim_expires_at = NULL`** (required by `V4` `CHECK` constraint!) with `available_at = clock_timestamp() + backoffDelay`.

---

## 8. Task 9.7 — Offer Expiration & Reassignment Worker

Runs periodically (e.g., every `1 s`, bounded batch) using index `ix_expiration` (`expires_at WHERE status = 'PENDING'`):

1. Query candidate IDs: `SELECT id, order_id FROM delivery_offers WHERE status = 'PENDING' AND expires_at <= clock_timestamp() ORDER BY expires_at LIMIT 50`.
2. For each candidate in its own short transaction (global lock order **`Order → DeliveryOffer`**):
   - Lock `orders` (`FOR UPDATE`), then `delivery_offers` (`FOR UPDATE`).
   - Revalidate `offer.status = 'PENDING' AND offer.expires_at <= clock_timestamp()`. (If already `ACCEPTED`/`CANCELLED`/`EXPIRED`, commit no-op.)
   - Update `delivery_offers SET status = 'EXPIRED' WHERE id = :offerId`.
   - Check if `orders.status = 'READY'` and no active assignment exists.
   - Insert a replacement `dispatch_jobs (order_id, status='PENDING', available_at=clock_timestamp())` with `ON CONFLICT DO NOTHING` (safe against `uq_live_job`!).
   - Commit expiration and retry enqueue **atomically**.
3. **No permanent blacklisting:** Attempted-rider exclusion expires after `cooldownWindow` (`60 s`). Once all nearby riders have been tried, the worker applies cooldown backoff and starts a new round using fresh location/capacity data.
4. **Even if the sweeper is delayed**, late acceptance remains strictly rejected by `clock_timestamp() < expires_at` (`V4` + Task 9.5).

*State/flow diagram:* See [03-offer-reassignment.drawio](../../diagrams/algorithms/03-offer-reassignment.drawio).

---

## 9. Task 9.8 — Retry & Bounded Exponential Backoff

```java
static Duration computeBackoff(int retryNumber, Duration baseDelay, Duration maxDelay, double jitterFraction) {
    int safeExp = Math.min(Math.max(retryNumber, 0), 30); // prevents long shift overflow
    long baseMs = baseDelay.toMillis();
    long maxMs  = maxDelay.toMillis();
    long expMs;
    try {
        expMs = Math.multiplyExact(baseMs, 1L << safeExp);
    } catch (ArithmeticException overflow) {
        expMs = maxMs;
    }
    long cappedMs = Math.min(maxMs, expMs);
    long jitterMs = jitterFraction <= 0 ? 0
        : Math.round(cappedMs * jitterFraction * ThreadLocalRandom.current().nextDouble());
    return Duration.ofMillis(Math.min(maxMs, cappedMs + jitterMs));
}
```

Baseline sequence (`baseDelay = 1 s`, `maxDelay = 10 s`, zero jitter): **`1s → 2s → 4s → 8s → 10s → 10s`**.

| Condition | Action |
|---|---|
| No eligible rider | Delayed retry (`PENDING` + backoff; **never** strand a valid `READY` order) |
| Offer expiration | Prompt redispatch (`available_at = now()`) |
| Capacity exhausted on accept (`P7001`) | Roll back accept TX; fresh TX marks `REJECTED` + redispatches |
| Temporary Redis failure | Delayed retry (`PENDING` + backoff) |
| Recoverable PG deadlock (`40P01`) | Bounded TX retry (max `2` retries outside TX) |
| Order `CANCELLED` / `DELIVERED` | Cancel job (`status = 'CANCELLED'`), stop dispatch |
| Persistent unexpected failure | Increment attempts; mark `FAILED` after hard operational cap, log `last_error`, alert admin |

Never call `Thread.sleep()` inside a dispatch worker transaction.

---

## 10. Complexity Analysis & Failure Handling

- **In-memory selection:** Let `C` = returned geo candidates, `E` = eligible subset. Filtering via `HashSet`/`HashMap`: **`O(C)` time, `O(C)` auxiliary space**; sorting/min: **`O(C log C)`** (or `O(C)` single-pass min).
- **Redis cost (separate from algorithm complexity):** `GEOSEARCH` is `O(N + log M)` where `M` = riders in `riders:geo` and `N` = returned elements; `ZMSCORE` is `O(C)`.
- **PostgreSQL cost:** Single batched `ANY(:ids)` lookup (`O(C log R)` index lookups) + partial index `ix_queue`/`ix_expiration` scans.
- **Failure handling:** Stale claim rolls back `TX-2b`; Redis timeout reschedules cleanly; DB conflict retries up to 2 times; `uq_pending_offer` and `uq_live_job` prevent duplicates at the storage layer.

## 11. Testing Strategy & References

- **Unit tests (planned):** Exact `59 s` vs `60 s` freshness boundary, missing/future timestamps, `COUNT ANY` absence, tie-breaking on equal distance, `attemptedIds` exclusion + cooldown reset, backoff overflow guard (`retryNumber = 100`).
- **Integration tests (planned, Testcontainers PG17 + Redis 7.4):** `10` concurrent workers claiming disjoint jobs, stale-claim rollback, Redis down during dispatch, expiration sweeper race vs acceptance, `300` orders / `100` riders evaluation load.
- **References:** `V1__actors.sql`, `V4__dispatch.sql`, `V6__indexes.sql`, `ADR-003`, `ADR-004`, `ADR-005`, `01-api-contract.md` (`API-04`, `API-06`–`API-08`), `03-redis-data-model.md`.

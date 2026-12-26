# Algorithm 04 — Haversine Distance, Dynamic ETA & Real-Time Tracking Distribution

> **Status:** Phase 09 implementation-ready specification (no Java SSE/ETA code yet). Aligned with `ADR-003`, `ADR-006`, `ADR-011`, and [04-sse-specification.md](../api/04-sse-specification.md).

Covers **Tasks 9.13, 9.14, and 9.15**.

---

## 1. Task 9.13 — Haversine Distance Algorithm

- **Earth radius:** `R = 6,371.0 km` (mean spherical radius).
- **Why both Redis GEO and Java Haversine?** Redis `GEOSEARCH` filters/ranks hundreds or thousands of online riders in sub-millisecond server calls; Java Haversine computes exact point-to-point remaining leg distances for stage-aware ETA recalculation and route comparisons (`Task 9.18`) without extra Redis round trips.
- **Safety:** Reject `NaN`/`Infinity` and out-of-range WGS84 coords (`lat ∈ [-90, 90]`, `lng ∈ [-180, 180]`; Redis GEO adds `|lat| <= 85.05112878`); clamp `a` into `[0.0, 1.0]` to guard floating-point rounding near antipodal points (`1 - a < 0` would produce `NaN` in `sqrt`!).

### Java 21 Reference Implementation
```java
public final class Haversine {
    private static final double EARTH_RADIUS_KM = 6_371.0;

    public static double distanceKm(double lat1, double lng1, double lat2, double lng2) {
        validateFinite(lat1, -90.0, 90.0, "lat1");
        validateFinite(lat2, -90.0, 90.0, "lat2");
        validateFinite(lng1, -180.0, 180.0, "lng1");
        validateFinite(lng2, -180.0, 180.0, "lng2");

        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dp = Math.toRadians(lat2 - lat1);
        double dl = Math.toRadians(lng2 - lng1);

        double sinHalfLat = Math.sin(dp / 2.0);
        double sinHalfLng = Math.sin(dl / 2.0);
        double a = sinHalfLat * sinHalfLat
                 + Math.cos(p1) * Math.cos(p2) * sinHalfLng * sinHalfLng;
        a = Math.min(1.0, Math.max(0.0, a));
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
        return EARTH_RADIUS_KM * c;
    }

    private static void validateFinite(double v, double min, double max, String name) {
        if (!Double.isFinite(v) || v < min || v > max) {
            throw new IllegalArgumentException("Invalid coordinate " + name + ": " + v);
        }
    }
}
```

### Deterministic Test Vectors (Python-Verified)
| Coordinates `(lat1, lng1) → (lat2, lng2)` | Exact Spherical Output (`R = 6,371 km`) |
|---|---:|
| `(0, 0) → (0, 0)` | `0.000000 km` |
| `(0, 0) → (0, 1)` | `111.194927 km` (`≈ 111.195 km`) |
| `(0, 0) → (1, 0)` | `111.194927 km` (`≈ 111.195 km`) |
| `(0, 0) → (0, 180)` | `20,015.086796 km` (`≈ 20,015.087 km`) |
| `(22.5726, 88.3639) → (22.5800, 88.3700)` | `1.034087 km` |

**Complexity:** Time `O(1)`, Auxiliary Space `O(1)`.

---

## 2. Task 9.14 — Stage-Aware Dynamic ETA Calculation

### Configurable Heuristic Assumptions
| Parameter | Initial Value |
|---|---:|
| `averageSpeedKmh` | `25.0 km/h` |
| `roadFactor` | `1.3` |
| `pickupBufferSeconds` | `120 s` |
| `locationIntervalSeconds` | `5 s` |

> **Heuristic note:** This model is a straight-line-scaled heuristic, **not** live traffic-aware road routing. Never fabricate ETA when location data is missing or stale.

### Stage Rules (Output Field: `eta_seconds`)
| Order State / Rider State | Formula / Output |
|---|---|
| No assigned rider (`PLACED`/`ACCEPTED`/`READY` unassigned) | `eta_seconds = null` (unavailable) |
| Active rider location missing or stale (`age >= 60 s`) | `eta_seconds = null` + emit `rider_offline` |
| Assigned, **before pickup** (`READY`) | `ceil(((riderToRestaurant + restaurantToCustomer) × roadFactor) / avgSpeed × 3600) + pickupBuffer` |
| Assigned, **after pickup** (`PICKED_UP`) | `ceil((riderToCustomer × roadFactor) / avgSpeed × 3600)` |
| `DELIVERED` | `eta_seconds = 0` |
| `CANCELLED` | Terminal `cancelled` tracking state (`eta_seconds` omitted/null) |

### Java 21 Reference Implementation
```java
static OptionalLong calculateEtaSeconds(
        OrderStatus status, boolean hasAssignedRider, boolean riderOnline,
        double riderToRestKm, double restToCustKm, double riderToCustKm,
        double avgSpeedKmh, double roadFactor, int pickupBufferSec) {
    if (status == OrderStatus.DELIVERED) return OptionalLong.of(0L);
    if (status == OrderStatus.CANCELLED || !hasAssignedRider || !riderOnline) return OptionalLong.empty();
    if (avgSpeedKmh <= 0 || roadFactor <= 0) throw new IllegalArgumentException("Speed/factor must be positive");

    double rawKm = (status == OrderStatus.PICKED_UP)
        ? riderToCustKm * roadFactor
        : (riderToRestKm + restToCustKm) * roadFactor;
    long travelSec = (long) Math.ceil((rawKm / avgSpeedKmh) * 3600.0);
    long total = (status == OrderStatus.PICKED_UP) ? travelSec : travelSec + pickupBufferSec;
    return OptionalLong.of(Math.max(0L, total));
}
```

### Verified Numerical Dry Runs
- **Before pickup (`2 km` rider→restaurant, `5 km` restaurant→customer):**
  - `distance = (2 + 5) × 1.3 = 9.1 km`
  - `travel = ceil(9.1 / 25 × 3600) = ceil(1310.4) = 1,311 s`
  - `ETA = 1,311 + 120 = 1,431 seconds` *(verified)*
- **After pickup (`3 km` remaining rider→customer):**
  - `distance = 3 × 1.3 = 3.9 km`
  - `ETA = ceil(3.9 / 25 × 3600) = ceil(561.6) = 562 seconds` *(verified)*

**Complexity:** Time `O(1)`, Auxiliary Space `O(1)`.

---

## 3. Task 9.15 — Real-Time Tracking Distribution (SSE)

### Thread-Safe Subscription Registry
```java
private final ConcurrentHashMap<UUID, Set<SseEmitter>> subscribers = new ConcurrentHashMap<>();
// Each set created via ConcurrentHashMap.newKeySet() — both map AND set are thread-safe!
```

### Subscribe-Then-Snapshot Algorithm (`GET /api/orders/{id}/track`)
1. Authenticate JWT (`CUSTOMER` owner; `ADMIN` optional) and run a short read-only PostgreSQL ownership check (`401`/`403`/`404` JSON `ApiError` before opening stream). Close DB connection immediately!
2. Create `SseEmitter` with configured timeout (`onCompletion`, `onTimeout`, `onError` all remove emitter from `subscribers` and delete empty map entry via `computeIfPresent`).
3. **Register emitter BEFORE reading snapshot** so concurrent updates during snapshot fetch are captured in a small per-connection buffer (monotonic `AtomicLong seq` per order).
4. Fetch current state from PostgreSQL (order/active assignment) + Redis (latest rider coords + `last_seen`, if assigned).
5. Send `event: snapshot`, then drain buffered events whose `version/timestamp` is strictly newer than the snapshot (prevents stale snapshots or out-of-order events from overwriting newer state!).
6. Return emitter; **zero DB connections or transactions held open**.

### Event Fan-Out & Resource Safety
- **Database events** (`OrderStatusChangedEvent`, `RiderAssignedEvent`, `OrderDeliveredEvent`, `OrderCancelledEvent`): delivered via `@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)`.
- **Location events** (`RiderLocationUpdatedEvent`): published **directly after Redis Lua update succeeds** (no DB TX is active!).
- **Slow-client protection:** Dispatch writes onto a bounded async executor or drop stale intermediate location frames (`rider_location` is superseded every `5 s`); catch `IOException` and evict dead emitters immediately so slow browsers never stall location ingestion.
- **Heartbeat:** Emit `: keep-alive\n\n` every `15–30 s`.
- **Terminal cleanup:** `delivered` / `cancelled` emit **once**, call `emitter.complete()`, and remove all emitters for `orderId`.
- **Scaling note:** In-memory `ConcurrentHashMap` serves single-instance deployments only. Multi-instance fan-out adds Redis Pub/Sub (`tracking:{orderId}`), which is **non-durable** — dropped messages recover via client reconnect + fresh `snapshot`.

### Complexity Analysis
- Register/remove emitter: `O(1)` average (`ConcurrentHashMap` + `ConcurrentHashMap.newKeySet()`).
- Fan-out per update: `O(S)` where `S` = active subscribers for that `order_id` (typically `1`).
- Total memory: `O(totalOpenStreams)`.

## 4. Testing Strategy & References
- **Unit tests (planned):** All 4 Haversine vectors, antipodal clamp, non-finite rejection, both ETA dry runs, unassigned/stale/delivered edge cases, out-of-order event suppression.
- **Integration tests (planned):** BOLA denial (`403`), subscribe-then-snapshot race, `5 s` push, `60 s` `rider_offline`, forced disconnect + reconnect, terminal `delivered` closure.
- **References:** `04-sse-specification.md`, `ADR-006`, `ADR-011`, `03-redis-data-model.md`.

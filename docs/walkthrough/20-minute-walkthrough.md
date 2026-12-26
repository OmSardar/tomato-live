# Tomato Live — 20-Minute AI Walkthrough Preparation Guide

> **Purpose:** Reference guide grounded strictly in the actual repository files so you can trace code live and defend every design decision (50% of the overall assessment). No generic scripts or invented benchmark numbers.

---

## 1. Time Allocation

| Time | Topic | Primary Files |
|---|---|---|
| 0–2 min | Project overview & modular monolith architecture | `README.md`, `diagrams/hld/02-system-architecture.drawio` |
| 2–5 min | Authentication, orders & idempotency | `SecurityConfig.java`, `JwtConfig.java`, `OrderTransitionPolicy.java`, `IdempotencyService.java` |
| 5–7 min | Signed payment webhook & replay protection | `WebhookVerifier.java`, `PaymentEvent.java`, `PaymentService.java` |
| 7–12 min | Asynchronous dispatch, locking & capacity | `DispatchQueue.java`, `DispatchWorker.java`, `OfferService.java`, `V4`–`V6` SQL |
| 12–15 min | Redis GEO, live SSE tracking & dynamic ETA | `RiderLocationStore.java`, `TrackingHub.java`, `EtaCalculator.java` |
| 15–17 min | Grounded AI customer support & delay policy | `GeminiRouter.java`, `OrderTools.java`, `DelayPolicy.java`, `SupportService.java` |
| 17–19 min | Concurrency ITs, simulator & SQL audit | `DispatchIT.java`, `simulate.py`, `audit.sql` |
| 19–20 min | Bonus rate limiter, limitations & scaling | `SupportRateLimit.java`, `limit20.py`, `final-submission.md` |

---

## 2. Verified Code-Navigation Map (All 17 Priority Files)

*(Line counts measured from local working tree; open exact file during walkthrough.)*

| # | File | Lines | Responsibility & Key Methods | Tx / Failure Notes |
|---:|---|---:|---|---|
| 1 | `src/main/java/tech/omslabs/tomatolive/dispatch/OfferService.java` | 243 | `getActiveOffers()`, `acceptOffer()`, `acceptOfferLocked()` | Redis check outside TX; lock order `orders -> dispatch_jobs -> delivery_offers -> riders -> delivery_assignments`; `clock_timestamp()` after lock; maps `P7001`/`23505` to `409` |
| 2 | `src/main/java/tech/omslabs/tomatolive/dispatch/DispatchWorker.java` | 396 | `pollAndDispatch()`, `processJob()`, `discoverCandidate()`, `applyDispatchDecisionLocked()` | Bounded `Semaphore(4)` + 4-thread pool; Redis outside DB lock; reschedules same `dispatch_jobs` row at `offer.expires_at`; records exact `NO_AVAILABLE_RIDER` vs `REDIS_UNAVAILABLE` |
| 3 | `src/main/java/tech/omslabs/tomatolive/dispatch/DispatchQueue.java` | 187 | `claimAvailableJobs()`, `rescheduleAtFenced()`, `rescheduleAfterDelayFenced()`, `completeFenced()`, `cancelFenced()` | `FOR UPDATE SKIP LOCKED` + `claim_token` + `claim_expires_at > clock_timestamp()` fencing; exponential retry backoff |
| 4 | `src/main/resources/db/migration/V5__assignments.sql` | 81 | `delivery_assignments`, `maintain_rider_load()` trigger | Sole owner of `riders.active_orders` (`+1` on INSERT, `-1` on close, `P7001` capacity, `P7002` mismatch, `P7003` delete block, `P7004` invalid mutation) |
| 5 | `src/main/resources/db/migration/V6__indexes.sql` | 47 | `uq_active_order`, `uq_pending_offer`, `uq_live_job`, `ix_queue`, `ix_recovery`, `ix_rider_offers` | Partial unique invariants + queue/recovery/dashboard lookup paths |
| 6 | `src/main/java/tech/omslabs/tomatolive/rider/location/RiderLocationStore.java` | 221 | `update()`, `current()`, `nearby()`, `cleanup()` | 4 atomic Lua scripts using Redis server `TIME`; `lng, lat` order; `< 60,000 ms` fresh; propagates Redis outage |
| 7 | `src/main/java/tech/omslabs/tomatolive/order/OrderTransitionPolicy.java` | 109 | `isLegalTransition()`, `validateOrderReadAccess()`, `validateTransition()` | Ownership → idempotent `DELIVERED` no-op → graph → role → payment `SUCCEEDED` |
| 8 | `src/main/java/tech/omslabs/tomatolive/order/IdempotencyService.java` | 164 | `validateKey()`, `computeFingerprint()`, `claimOrReplay()`, `storeResponse()` | `UNIQUE (customer_id, idempotency_key)` + deferred FK; length-prefixed SHA-256 fingerprint; constant-time compare |
| 9 | `src/main/java/tech/omslabs/tomatolive/payment/WebhookVerifier.java` | 98 | Raw-body HMAC-SHA256 `X-Signature` verification | Verifies `utf8(t + ".") + rawBodyBytes` + replay window before JSON parsing |
| 10 | `src/main/java/tech/omslabs/tomatolive/payment/PaymentService.java` | 142 | `processVerifiedEvent()`, `handleExistingEvent()` | `payment_events` PK `(provider, event_id)`; lock `orders -> payments`; identical replay `200`, conflict `409`; leaves `orders.status = PLACED` |
| 11 | `src/main/java/tech/omslabs/tomatolive/tracking/TrackingHub.java` | 308 | `subscribe()`, `refresh()`, `detectEvent()`, `enqueueWrite()`, `drainWrites()` | Virtual threads; single-flight coalescing; `max-connections: 500`; `15s` keep-alive; `15m` cap or JWT `exp`; skips DB/Redis when idle |
| 12 | `src/main/java/tech/omslabs/tomatolive/tracking/EtaCalculator.java` | 83 | `haversineMeters()`, `estimateSeconds()` | Clamped Haversine; `20 km/h`, `1.25x`, `120s` pickup buffer; `READY` = 2-seg+120s, `PICKED_UP` = 1-seg, `DELIVERED` = `0` |
| 13 | `src/main/java/tech/omslabs/tomatolive/support/SupportService.java` | 153 | `ask()`, `diagnoseForAdmin()`, `buildAnswer()` | Ownership pre-Gemini → router → repeat ownership → deterministic Java answer templates |
| 14 | `src/main/java/tech/omslabs/tomatolive/support/OrderTools.java` | 231 | `authorize()`, `read()`, `operations()`, `enrich()` | Scoped SQL `WHERE id = ? AND customer_id = ?` (`404`); Redis errors map to `UNAVAILABLE` (not `OFFLINE`) |
| 15 | `src/test/java/tech/omslabs/tomatolive/order/DispatchIT.java` | — | 9 concurrency/race IT methods | 8 workers, 12 accepts, 4 orders / 2 slots, 30s expiry, lock-wait crossing, crash recovery, cancel/expire/worker races |
| 16 | `src/main/java/tech/omslabs/tomatolive/support/SupportRateLimit.java` | — | `enforce()`, `FIXED_WINDOW_SCRIPT` | Bonus Redis Lua fixed window (`10 / 30s`) on `POST /api/support/ask` only; deliberate fail-open |
| 17 | `simulator/simulate.py` | — | `call`, `compete`, `create`, `ping_loop`, `poll`, `deliver`, `track`, `run`, `report` | External `asyncio`/`aiohttp` client; localhost-only; HMAC webhooks; streaming SSE; nearest-rank percentiles |

---

## 3. Dispatch & Concurrency Questions (20)

1. **Why is dispatch asynchronous?** `POST /api/orders/{id}/status` (`READY`) commits order status + `dispatch_jobs` row in one short PG TX and returns immediately without blocking HTTP threads on Redis discovery or 30s offer waiting.
2. **Why PostgreSQL as a queue?** Avoids adding Kafka/RabbitMQ/Redis Streams while guaranteeing atomic commit of `orders.status = READY` and the `dispatch_jobs` row in the same ACID transaction.
3. **How does `FOR UPDATE SKIP LOCKED` work?** Multiple workers query due `PENDING` or lease-expired `PROCESSING` rows and skip rows locked by another worker, preventing contention and duplicate claims (`DispatchQueue.java`).
4. **How do multiple workers claim different jobs?** `CLAIM_SQL` atomically selects disjoint IDs via `SKIP LOCKED`, sets `status = 'PROCESSING'`, generates a fresh `claim_token`, and increments `attempt_count` before committing.
5. **What prevents duplicate active assignments?** Defense in depth: global lock order in `OfferService`, `delivery_offers` conditional `UPDATE ... WHERE status = 'PENDING'`, and partial unique index `uq_active_order` (`V6__indexes.sql`).
6. **Why is order locking necessary?** Serializes competing acceptances, cancellations, and worker expirations on the same order (`orders FOR UPDATE` is lock step 1 everywhere).
7. **Why is a partial unique index necessary?** Even if application logic regressed across replicas, PostgreSQL physically forbids two active rows in `delivery_assignments` (`uq_active_order`), two pending offers (`uq_pending_offer`), or two live jobs (`uq_live_job`).
8. **How do rider row locks protect capacity?** `OfferService` locks `riders FOR UPDATE OF r` and checks `active_orders < capacity`; the `V5` `assignment_load` AFTER INSERT trigger atomically increments with `AND active_orders < capacity`, raising `P7001` otherwise.
9. **Why do pending offers reserve capacity?** `RiderCandidateService` filters `(active_orders + unexpired_pending_offers) < capacity` so dispatch doesn't spam a single slot with multiple simultaneous offers across orders.
10. **What happens when an offer expires?** Creating an offer reschedules the same `dispatch_jobs` row to `available_at = offer.expires_at`. Once due, `DispatchWorker` flips the offer to `EXPIRED` and searches for the next eligible rider (preferring unoffered riders first).
11. **What if acceptance begins before expiration but waits on a lock past it?** `OfferService` samples `SELECT clock_timestamp()` **after** acquiring all row locks and repeats `WHERE ? < expires_at` in SQL; `V4` also enforces `CHECK (accepted_at < expires_at)`.
12. **Why `clock_timestamp()` instead of `now()`?** `now()` is frozen to transaction start time — waiting 3 seconds on a row lock would read a stale pre-wait timestamp and wrongly accept an expired offer.
13. **Why are worker leases required?** If a worker JVM crashes mid-processing, `PROCESSING` jobs with `claim_expires_at <= clock_timestamp()` automatically become reclaimable by another worker.
14. **Why are claim tokens required?** Every fenced update (`rescheduleAtFenced`, `completeFenced`, etc.) requires `WHERE claim_token = ? AND claim_expires_at > clock_timestamp()`, blocking a paused/stale Worker A from overwriting Worker B.
15. **What happens when a worker crashes?** No lost `READY` orders: after the `15s` lease expires, another worker claims the job with a new `claim_token` and proceeds; partial uncommitted writes roll back automatically.
16. **What happens when all riders are busy?** Worker records `last_error = 'NO_AVAILABLE_RIDER'` (if discovery returned empty cleanly) and reschedules with bounded exponential backoff (`1s` → `10s`).
17. **What happens when Redis becomes unavailable?** Discovery catches Redis exceptions, records `last_error = 'REDIS_UNAVAILABLE'` (never `NO_AVAILABLE_RIDER`), and retries; `OfferService` checks Redis outside DB locks so no DB locks hang.
18. **How do you prevent cancellation and acceptance races?** Both `OrderService.updateStatus` and `OfferService.acceptOffer` lock `orders` first, then `dispatch_jobs`, `delivery_offers`, `riders`, `delivery_assignments` — eliminating deadlocks and ensuring cancelled orders never gain active assignments.
19. **How do you release rider capacity?** Closing an active assignment (`UPDATE delivery_assignments SET ended_at = ..., end_reason = 'DELIVERED'|'CANCELLED' WHERE ended_at IS NULL`) fires `V5` `maintain_rider_load()` exactly once; Java never updates `riders.active_orders`.
20. **Is your queue exactly-once?** **At-least-once** delivery with **idempotent / fenced exactly-once business effects** (via `claim_token`, partial unique indexes, and conditional SQL updates).

---

## 4. Authentication, Orders & Payment Questions (12)

1. **How does JWT authentication work?** Spring Security OAuth2 Resource Server validates HS256 signature, `exp`, `iss`, `aud`, UUID `sub`/`actor_id`, and known `role` claim (`JwtConfig.java`), mapping `role` → `ROLE_<ROLE>`.
2. **How do roles differ from resource ownership?** Roles restrict *which endpoints* a class of actor can hit (`SecurityConfig.java`); ownership checks restrict *which specific order/rider/offer* that `actor_id` owns inside services/SQL.
3. **How do you reject expired tokens?** `JwtTimestampValidator` (`clockSkew: 30s`) rejects expired JWTs with `401 INVALID_TOKEN`; active SSE streams also cap `streamDeadline` at `jwt.getExpiresAt()`.
4. **How do you prevent another customer accessing an order?** `GET /api/orders/{id}` verifies `order.customerId().equals(identity.actorId())` (`403`); `POST /api/support/ask` filters `WHERE id = ? AND customer_id = ?` (`404` to hide order existence).
5. **How does idempotency work?** `IdempotencyService` generates `orderId` in Java, inserts into `idempotency_records` with `ON CONFLICT DO NOTHING` using a `DEFERRABLE INITIALLY DEFERRED` FK, stores the `201` JSON response in the same TX, and replays identical requests verbatim.
6. **How are idempotency keys scoped?** `UNIQUE (customer_id, idempotency_key)` — Customer A and Customer B can independently use `"order-1"`.
7. **What happens if duplicate requests arrive concurrently?** The DB unique index allows one writer to claim the key; concurrent threads block until commit, then read the committed `request_hash` and either replay (`201`) or throw `409 IDEMPOTENCY_CONFLICT`.
8. **Why HMAC for payment webhook verification?** External payment providers don't hold user JWTs; HMAC-SHA256 proves possession of the shared secret and detects payload tampering.
9. **Why verify the raw request body?** Re-serializing parsed JSON changes whitespace/key ordering/number formatting and breaks cryptographic signatures; `WebhookVerifier` hashes `utf8(t + ".") + rawBodyBytes`.
10. **How do you prevent payment replay?** Timestamp window check (`±300s`, rejecting `STALE_WEBHOOK`) plus durable `payment_events` PK `(provider, event_id)`. Identical replays return `200` idempotent ack; conflicting payloads return `409 DUPLICATE_PAYMENT_EVENT`.
11. **Why no JWT on the webhook?** The webhook is a server-to-server provider callback authenticated by `X-Signature`.
12. **Why must payment succeed before acceptance?** `OrderTransitionPolicy` blocks `PLACED -> ACCEPTED` unless `payments.status == 'SUCCEEDED'` (`409 PAYMENT_REQUIRED_FOR_ACCEPTANCE`).

---

## 5. Redis, Tracking & ETA Questions (16)

1. **Why Redis GEO?** High-frequency 5-second location overwrites (`100` riders ≈ `20/s`, `10,000` city riders ≈ `2,000/s`) stay O(log N) in memory without bloating PostgreSQL WAL/indexes.
2. **Why not store every location update in PostgreSQL?** Every ping would generate MVCC dead tuples and index churn with zero durability benefit over ephemeral latest coordinates.
3. **How do you find nearby riders?** `NEARBY_ONLINE_SCRIPT` executes `GEOSEARCH ... FROMLONLAT lng lat BYRADIUS 5000 m ASC WITHDIST` and filters members with fresh `riders:last_seen` scores atomically.
4. **How do you detect offline riders?** `now - last_seen >= 60_000 ms` using Redis server `TIME` inside Lua (no app-clock skew; independent of cleanup job).
5. **What happens when riders reconnect?** `UPDATE_SCRIPT` atomically writes `GEOADD` and `ZADD` using server `TIME`, immediately making the rider online again.
6. **How do location writes scale?** O(log N) in-memory overwrite per rider; constant memory per rider regardless of ping frequency.
7. **Why SSE instead of WebSockets?** Live order tracking is unidirectional (server → customer) over plain HTTP/HTTPS with native reconnection semantics and simpler proxy compatibility.
8. **How does an SSE connection remain open?** Spring MVC `SseEmitter` holds the async servlet response open (`DispatcherType.ASYNC` permitted); `TrackingHub` emits `:keep-alive` every `15s` and disables compression/buffering.
9. **How do you support multiple subscribers?** `ConcurrentHashMap<UUID, Set<Subscriber>>` keyed by `orderId` allows multiple tabs/devices; `loadBatch` fetches each order once per cycle and deduplicates shared rider Redis lookups.
10. **How do you prevent subscriber leaks?** Idempotent `AtomicBoolean closed` cleanup in `onCompletion`, `onTimeout`, `onError`, IO failure, terminal status, JWT expiry, `15m` max lifetime, and `DisposableBean.destroy()`.
11. **What if JWT expires mid-stream?** `streamDeadline = min(now + 15m, jwtExpiresAt)` sets both the `SseEmitter` timeout and refresh-loop check, closing the stream automatically on expiry.
12. **How does Haversine work?** Great-circle spherical distance (`R = 6,371,000 m`), clamped to `[0, 1]` before `atan2`/`sqrt` against antipodal floating-point overshoot (`EtaCalculator.java`).
13. **ETA before pickup (`READY`)?** `(rider→restaurant + restaurant→customer) * 1.25 / (20 km/h in m/s) + 120s` pickup buffer.
14. **ETA after pickup (`PICKED_UP`)?** `(rider→customer) * 1.25 / (20 km/h in m/s)` (single remaining segment).
15. **Why might ETA increase?** Rider moved away from the restaurant/customer, GPS drifted, or a different rider was assigned after timeout.
16. **What happens when delivered?** Final `status` event sends `eta_seconds: 0`, `rider_id: null`, `rider_online: null`, `location: null`, calls `complete()`, and removes the subscriber immediately.

---

## 6. AI Support & Rate Limiting Questions (15)

1. **How does Gemini function calling work?** `GeminiRouter` posts only `systemInstruction`, 2 zero-arg `functionDeclarations`, `mode: "ANY"`, `allowedFunctionNames`, and the customer's question via `java.net.http.HttpClient` + `x-goog-api-key`.
2. **Why only two tools?** Minimal surface area: `get_order_progress` and `diagnose_delay` cover every supported read-only customer intent.
3. **Why no `order_id` argument?** Eliminates prompt-injection IDOR; Java binds the validated request `order_id` and JWT `actor_id` itself.
4. **How do you avoid invented statuses?** Every response field and sentence is built deterministically in Java (`SupportService.buildAnswer`) from PostgreSQL + Redis + `EtaCalculator` + `DelayPolicy`.
5. **How do you prevent prompt injection?** System prompt isolation, strict tool allowlist, rejecting non-empty args/multiple calls/free text/malformed JSON, SQL ownership filter, and template-only output.
6. **How does ownership protection work?** `OrderTools.authorize` runs `WHERE id = ? AND customer_id = ?` (`404`) before calling Gemini, then `read` repeats it post-routing.
7. **Why construct responses in Java?** Zero hallucination risk, deterministic phrasing, lower latency, and no PII sent to Gemini.
8. **How is delay classified?** `DelayPolicy` evaluates 7 deterministic categories in strict precedence using verified DB/Redis evidence and configurable `15m`/`30m` assumptions.
9. **What if Gemini is unavailable?** Falls back to `ToolRouter.localFallback(question)` (`Locale.ROOT` keywords) with `X-Support-Router: local` and real DB/Redis facts.
10. **How do you verify real Gemini routing?** Assert `X-Support-Router: gemini` and expected `X-Support-Tool` (`live19.py --require-gemini` / `Check-Support.ps1 -RequireGemini`).
11. **Why avoid RAG?** Order state is structured, mutable, real-time OLTP data — not static documents.
12. **How do you control provider usage?** `Semaphore(8)` non-blocking `tryAcquire()` (released in `finally`), `2s` connect / `4s` request timeouts, plus bonus Redis per-customer rate limiting.
13. **How does Redis rate limiting work?** `SupportRateLimit` runs a Lua fixed-window counter keyed by `tomato:support:limit:v1:<customerId>` (`10` req / `30s`, `429 RATE_LIMITED` + `Retry-After`) strictly on `POST /api/support/ask`.
14. **Why is Lua execution atomic?** Redis runs Lua scripts single-threaded without interleaving other commands, preventing race windows between `INCR`, `PEXPIRE`, and `PTTL`.
15. **Rate limiter limitations?** Fixed-window allows boundary bursts, quotas are per-customer (new eval identities get fresh buckets), and fail-open disables per-customer enforcement during Redis outages (provider semaphore/timeouts still protect Gemini).

---

## 7. Testing & Scalability Questions (15)

1. **How do you test race conditions?** `ConcurrencyTestUtils` parks threads on `CountDownLatch`/`CyclicBarrier` and releases them simultaneously with bounded timeouts against real PostgreSQL/Redis in Testcontainers.
2. **Twelve parallel acceptance requests?** `DispatchIT` expects `1` success, `11 × 409`, `1` active assignment, `active_orders == 1`. *(Execution currently pending Docker Desktop.)*
3. **Four orders competing for two slots?** `DispatchIT.fourOrdersCompetingForFreshTwoSlotRider...` expects `2` assigned, `2 × 409`, `active_orders == 2`, then releases cleanly via cancel + deliver.
4. **Why is final DB state insufficient?** A rider could spike to 3 concurrent orders and finish them all, leaving `active_orders == 0`.
5. **How do you reconstruct historical rider workload?** `simulator/audit.sql` runs half-open `[assigned_at, ended_at)` sweep-line windows (`end = -1` sorted before `start = +1`).
6. **Why Python for the simulator?** True black-box HTTP client exercising auth, HMAC, JSON, and streaming SSE outside the JVM.
7. **What is `asyncio`?** Single-threaded cooperative event-loop concurrency driving hundreds of rider ping/poll/order/SSE coroutines cleanly.
8. **How do 100 riders generate 20 updates/s?** `100 riders / 5s interval = 20 req/s` (+ delivery-leg steps).
9. **How can 100 riders finish 300 orders with capacity 2?** `100 × 2 = 200` concurrent slots max, so `DELIVERED` must release slots via the `V5` trigger for reuse.
10. **What are P50, P95, P99?** Nearest-rank (`ceil(p * n)`) median, 95th, and 99th percentile latencies.
11. **How is dispatch latency measured?** `READY` HTTP request start → rider offer accept `200 OK` (includes scheduling, Redis discovery, offer write, polling, and accept TX).
12. **What did your actual benchmarks achieve?** **Not yet executed locally** (Docker Desktop stopped; `.venv` pending `aiohttp` install). Do not quote the prompt's isolated reference numbers (`~2.01s` / `~111.4s`) as this app's measured results.
13. **What happens if the app restarts?** Valid JWTs remain accepted (`JWT_SECRET` persistent), PG retains orders/jobs/offers/assignments, expired `PROCESSING` leases recover, riders restore online status on next ping, and SSE clients reconnect for a fresh snapshot.
14. **How could it scale horizontally?** Stateless Spring Boot replicas sharing PG `SKIP LOCKED` queue + Redis GEO + Redis rate limiter, plus Redis Pub/Sub or Streams fan-out for cross-instance SSE and PgBouncer/read replicas.
15. **Current bottlenecks?** Single-instance SSE hub, `200ms` dispatch poll interval, Hikari pool (`10` default / `12` prod), `Semaphore(4)` worker pool, `2s` simulator offer poll adding tail latency, and single-instance AI semaphore.

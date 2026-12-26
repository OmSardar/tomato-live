# High-Level Design — Tomato Live

> [!NOTE]
> **Status & Source Notice:** This document translates Phases 01–04 (Requirements, Capacity Estimates, Technology Stack, and `ADR-001`–`ADR-014`) into the High-Level Design for **Tomato Live**. **No Spring Boot application, database migrations, Dockerfiles, or live deployments exist yet.** Where the standalone competition brief is absent from the repository, contract-specific assumptions (e.g., webhook signature header format, DB-backed queue eligibility, hosting choice, and AI model) remain explicitly flagged.

> [!WARNING]
> **SVG Export Status:** All seven editable native Draw.io sources exist under `diagrams/hld/*.drawio` and have passed structural XML and geometric validation (`0` box overlaps, `0` edge-through-box collisions, `0` dangling edges). Because no headless Draw.io CLI executable (`draw.io` / `drawio`) is installed in this environment, the corresponding `.svg` exports referenced below have **not yet been generated** and require manual export via VS Code Draw.io Integration (`File → Export as → SVG...`).

---

## 1. Introduction

Tomato Live is a real-time, city-scale food delivery backend coordinating approximately **50,000 orders/day** (`300 orders`, `100 riders`, `120 s` evaluation target) across customers, restaurants, delivery riders, payment providers, administrators, and grounded AI support. This HLD defines system boundaries, modular-monolith decomposition, data flows, concurrency-safe asynchronous dispatch, real-time SSE tracking, proposed deployment topology, failure handling, security, and trade-offs.

---

## 2. Architectural Objectives

1. **Zero-Violation Correctness (`NFR-020`–`NFR-026`):** `0` duplicate active assignments, `0` rider capacity violations, `0` duplicate idempotent orders/payments, `0` accepted expired offers, `0` illegal state transitions, and `0` double capacity releases.
2. **Non-Blocking Dispatch (`BR-05`, `BR-06`):** Marking an order `READY` atomically enqueues durable work without blocking the restaurant's HTTP request on rider discovery or 30-second offer timeouts.
3. **High-Frequency Location Offload (`NFR-002`, `NFR-007`):** Keep `5 s` rider location updates (`20` eval / `2,000` city-peak RPS) off transactional OLTP write paths via Redis GEO.
4. **Authorized Real-Time Visibility (`BR-16`, `NFR-004`):** Deliver order-scoped SSE updates and Haversine ETA estimates only after assignment, closing on `DELIVERED` or `CANCELLED`.
5. **Grounded AI Support (`BR-17`, `NFR-015`):** Constrain LLM responses strictly to authenticated, read-only order data with deterministic fallback on provider outages.
6. **Solo-Developer Maintainability (`ADR-001`):** Single modular Spring Boot `4.2.1` / Java `21` deployment artifact with minimal operational overhead.

---

## 3. Architectural Style

Tomato Live uses a **Modular Monolith** ([`ADR-001`](03-architecture-decisions.md#adr-001-modular-monolithic-architecture)) packaged as a single Spring Boot `4.2.1` application with **14 cohesive business modules** (`auth`, `customer`, `restaurant`, `order`, `payment`, `rider`, `location`, `dispatch`, `tracking`, `support`, `evaluation`, `admin`, `common`, `config`). `offer`, `assignment`, and queue-access logic sit as explicit subcomponents inside `dispatch`. No microservices, separate API gateway, Kafka, or RabbitMQ brokers are introduced.

---

## 4. System Context Diagram

![System Context Diagram](../../diagrams/hld/01-system-context.svg)

- **Source:** [01-system-context.drawio](../../diagrams/hld/01-system-context.drawio) *(1920 × 1080, C4 Level 1)*
- **Purpose:** Establishes the single system boundary (`Tomato Live Backend`), its four human actors, and three external software systems without exposing internal databases, Redis, workers, or code structure.
- **Main Components & Responsibilities:**
  - **Tomato Live Backend:** Orchestrates order lifecycle, payment verification, asynchronous dispatch, live tracking/ETA, and grounded AI support.
  - **Human Actors:** Customer, Restaurant, Delivery Rider, Administrator.
  - **External Systems:** Mock Payment Provider (signed webhooks), Gemini AI Provider *(provisional — function calling)*, Evaluation System (automated API harness).
- **Primary Communication Flows:** Customer places/views/cancels orders & receives SSE tracking/ETA/support; Restaurant accepts orders & marks `READY`; Rider sends `5 s` location/delivery updates & receives delivery offers; Admin monitors operations; Payment Provider sends signed HMAC webhooks; AI Provider exchanges tool calls and grounded answers; Evaluation System runs automated API checks.
- **Requirements & ADRs:** `M1`–`M7`, `ENG`, `FR-001`–`FR-095`, `ADR-001`.
- **Constraints:** Internal infrastructure (PostgreSQL, Redis, workers) is intentionally omitted at C4 Level 1.

---

## 5. High-Level System Architecture

![High-Level System Architecture](../../diagrams/hld/02-system-architecture.svg)

- **Source:** [02-system-architecture.drawio](../../diagrams/hld/02-system-architecture.drawio) *(2400 × 1420, 4 horizontal layers)*
- **Purpose:** Primary one-minute overview of the modular monolith across four horizontal layers.
- **Layers & Responsibilities:**
  1. **Layer 1 — Clients (API Consumers):** Customer, Restaurant, Rider, Admin, and Evaluation clients (no mandatory frontend application).
  2. **Layer 2 — API & Security (embedded, no separate gateway):** REST Controllers, Spring Security, JWT Validation, RBAC, Resource Ownership Authorization, Jakarta Bean Validation, Exception Handling, and optional Rate Limiting (`B3`). Routes: `/api/orders/**` (JWT), `/api/riders/**` (JWT), `/api/support/**` (JWT), `/api/payments/webhook` (HMAC), `/api/eval/actors` (env flag), `/docs` (public OpenAPI).
  3. **Layer 3A — Business Modules:** `Auth & Actors`, `Order & Payment`, `Rider & Location`, `Offer & Assignment`, `Tracking & Support`, `Eval & Admin`.
  4. **Layer 3B — Async Workers & Runtime Components:** Background workers (`Dispatch Worker` [4 slots], `Rider Discovery`, `Offer Generator`, `Offer Expiration Worker`, `Retry Scheduler`, `Job Recovery`) plus **in-process runtime components** (`ETA Calculator`, `SSE Gateway` — neither requires a durable job queue).
  5. **Layer 4 — Storage & External Integrations:** **PostgreSQL 17** (authoritative domain tables + `dispatch_jobs` durable queue inside the same DB boundary), **Redis 7.4** (`riders:geo`, `riders:last_seen`, optional `ratelimit:*` / `tracking:*`), Mock Payment Provider, and Gemini AI Provider *(provisional)*.
- **Key Flows:** All 19 architectural interactions connect through the single application boundary: REST requests → security/validation → domain services → atomic `READY` + enqueue in PG → async worker claim (`SKIP LOCKED`) → Redis `GEOSEARCH` + PG capacity check → 30s offer creation → transactional offer acceptance → expiration/retry/recovery workers → Redis location ingestion → after-commit tracking events → ETA calculation → SSE push → authorized AI tool-calling support.
- **Requirements & ADRs:** `FR-001`–`FR-099`, `NFR-001`–`NFR-042`, `ADR-001`–`ADR-009`, `ADR-011`, `ADR-012`.
- **Constraints:** No Kafka/RabbitMQ/Redis Streams dispatch queue (`ADR-004`); Spring Security runs inside the monolith.

---

## 6. Component Architecture

![Internal Component Diagram](../../diagrams/hld/03-component-diagram.svg)

- **Source:** [03-component-diagram.drawio](../../diagrams/hld/03-component-diagram.drawio) *(2200 × 1260, UML component notation)*
- **Purpose:** Maps internal module boundaries, subcomponents, and acyclic dependencies matching Phase 04's 14-module layout.
- **Module Organization:**
  - Top-level modules: `auth`, `customer`, `restaurant`, `order`, `payment`, `rider`, `location`, `dispatch`, `tracking`, `support`, `evaluation`, `admin`, `config`, `common`.
  - **`dispatch` subcomponents:** `Dispatch Queue Access` (`SKIP LOCKED`, lease recovery, retries), `offer` (30s offers, expiry sweep, exclusions), `assignment` (single active assignment, atomic capacity reservation).
  - **`tracking` subcomponents:** `ETA Calculator` (Haversine heuristic), `SSE Gateway` (`SseEmitter` registry & heartbeats).
  - **`support` subcomponents:** `Authorized Support Tools` (read-only, ownership-checked), `Delay Classifier & Adapter` (`AiProvider`, `GroundingValidator`, fallback).
- **Transactional Coordination:** Where multiple modules participate in one invariant (e.g., `order` marking `READY` + `dispatch` inserting a job; `dispatch` accepting an offer + `rider` reserving capacity), coordination occurs inside a single Spring-managed PostgreSQL transaction rather than via distributed HTTP calls.
- **External Dependencies Outside Boundary:** PostgreSQL 17, Redis 7.4, Mock Payment Provider, Gemini AI Provider.
- **Requirements & ADRs:** `NFR-033`, `ADR-001`, `ADR-004`, `ADR-008`.
- **Constraints:** Zero circular module dependencies; `common` depends on no business module; no class-level method signatures included at HLD level.

---

## 7. Data Flow Architecture

![Data Flow Diagram](../../diagrams/hld/04-data-flow.svg)

- **Source:** [04-data-flow.drawio](../../diagrams/hld/04-data-flow.drawio) *(2300 × 1320, Level 1 DFD)*
- **Purpose:** Traces movement of *information* (not control timing) across external entities, processes, and logical data stores.
- **Processes:** `1.0 Manage Orders`, `2.0 Verify Payment`, `3.0 Manage Locations`, `4.0 Dispatch Orders`, `5.0 Track Delivery & ETA`, `6.0 Customer Support`, plus formal supporting processes `7.0 Offer Retrieval & Accept`, `8.0 Admin Monitoring`, `9.0 Provision Eval Actors`.
- **Data Stores:** `D1 Orders (PG)`, `D2 Payments (PG)`, `D3 Dispatch Jobs (PG)`, `D4 Rider Locations (Redis)`, `D5 Offers & Assignments (PG)`, `D6 Actor Information (PG)`, `D7 Order History (PG)`.
- **Formal DFD Rules Enforced:** Zero direct external-entity ↔ data-store connections; zero direct data-store ↔ data-store connections; every data store (`D1`–`D7`) connects to at least one process.
- **Requirements & ADRs:** `FR-009`–`FR-092`, `ADR-002`–`ADR-004`.

---

## 8. Asynchronous Dispatch Architecture

![Asynchronous Dispatch Architecture](../../diagrams/hld/05-dispatch-architecture.svg)

- **Source:** [05-dispatch-architecture.drawio](../../diagrams/hld/05-dispatch-architecture.drawio) *(2320 × 1420, 4 vertical swimlanes)*
- **Purpose:** Details the highest-weight (`M4`, 20 marks) correctness-critical workflow across four lanes: **1. HTTP Request (`READY`)**, **2. PostgreSQL Queue (`dispatch_jobs`)**, **3. Dispatch Worker & Recovery**, and **4. Rider, Acceptance & Expiration**.
- **Key Mechanics:**
  1. **Atomic `READY` + Enqueue:** Inside a single ACID transaction, `UPDATE orders SET status='READY'` and `INSERT INTO dispatch_jobs` commit together before returning HTTP 200—eliminating the dual-write loss window.
  2. **Claim-Then-Process (`SKIP LOCKED`):** Workers (`4` initial slots) claim due jobs with `FOR UPDATE SKIP LOCKED`, set `PROCESSING` + claim token + `claim_expires_at`, and commit the claim before querying Redis GEO (`lon, lat`, `5 km`), filtering stale riders (`last_seen >= 60 s`), checking authoritative PG capacity, and excluding prior timed-out/rejected candidates.
  3. **No Eligible Rider:** Order remains `READY`; job is rescheduled with delayed backoff (`run_at = now + delay`) — zero busy waiting.
  4. **Non-Blocking 30s Offer Generation:** Creates a unique `PENDING` offer (`expires_at = now + 30s`), completes the dispatch job immediately, and frees the worker slot—**never sleeping 30 seconds**.
  5. **Independent Offer Expiration:** Expiration scheduler conditionally transitions `PENDING → EXPIRED` where `expires_at <= clock_timestamp()`, records rider exclusion for the round, and durably reschedules discovery.
  6. **Transactional Offer Acceptance:** Locks rows in consistent order (**`order` → `offer` → `rider`**), validates rider ownership, `PENDING` status, **`expires_at > clock_timestamp()`**, `READY` order status, zero active assignments, rider eligibility, executes atomic conditional capacity update (`WHERE active_count < max_capacity`), creates active assignment, marks offer `ACCEPTED`, and commits—rolling back everything on any failure.
  7. **PostgreSQL Clock Nuance:** Uses **`clock_timestamp()`** (not transaction-start `NOW()` / `CURRENT_TIMESTAMP`) so offer-expiration checks remain exact even if the transaction waited on row locks!
  8. **Crash Recovery & Idempotency:** Expired leases (`claim_expires_at < clock_timestamp()`) are reclaimed by `Job Recovery`. Because reclamation can re-run a job, handlers are idempotent, check claim ownership tokens, and rely on partial unique indexes.
  9. **Post-Commit Tracking:** `rider_assigned` events emit **only after** the assignment transaction commits.
- **Illustrative Rider Selection Example** *(hypothetical walkthrough scenario, not measured telemetry)*:

| Rider | Distance | Capacity | Active Orders | Last Ping | Outcome |
|---|---:|---:|---:|---:|---|
| R1 | `0.5 km` | `2` | `2` | `3 s` | **Excluded** — capacity full (`2/2`) |
| R2 | `0.8 km` | `2` | `1` | `75 s` | **Excluded** — location stale (`>= 60 s`) |
| R3 | `1.1 km` | `2` | `1` | `4 s` | **1st Offer** — nearest eligible rider |
| R4 | `1.3 km` | `2` | `0` | `2 s` | **Next Candidate** if R3 times out (assigned only after valid TX) |
| R5 | `2.5 km` | `2` | `0` | `6 s` | Standby |

- **Requirements & ADRs:** `FR-047`–`FR-067`, `NFR-003`, `NFR-005`, `NFR-012`–`NFR-014`, `NFR-020`–`NFR-026`, `ADR-004`, `ADR-005`.

---

## 9. Real-Time Tracking Architecture

![Real-Time Tracking Architecture](../../diagrams/hld/06-tracking-architecture.svg)

- **Source:** [06-tracking-architecture.drawio](../../diagrams/hld/06-tracking-architecture.drawio) *(2300 × 1320)*
- **Purpose:** Models both **Flow A** (5s rider location ingestion & ETA recalculation) and **Flow B** (authorized customer SSE subscription, snapshot synchronization, and streaming).
- **Snapshot & Event Synchronization (Gap-Free Strategy):**
  1. Authenticate JWT and verify `order.customer_id == caller` (re-checked on every reconnect).
  2. **Register subscriber emitter + temporary per-connection buffer FIRST** in the SSE Connection Registry.
  3. Read authoritative tracking `snapshot` (order status, active assignment, latest coords, ETA, monotonic version/timestamp) from PG/Redis.
  4. Flush `snapshot` to client, then drain/deduplicate any buffered events strictly newer than the snapshot version/timestamp.
  5. Switch directly to live streaming (`order_status`, `rider_assigned`, `rider_location`, `eta_updated`, `rider_offline`, terminal `delivered`/`cancelled`).
- **Security & Resource Rules:** No DB connections pinned across SSE lifetime; rider coordinates exposed only after active assignment; stale coords (`>= 60 s`) emit `rider_offline`; bounded buffers protect against slow clients; heartbeats (`15–30 s`) prevent idle drops; `fetch()` streaming carries `Authorization: Bearer <jwt>` so access tokens never enter URL query parameters or logs; disable compression and set `X-Accel-Buffering: no`.
- **ETA Disclaimer:** Haversine heuristic (`R=6371 km`, `25 km/h`, `1.3×` road factor, `2 min` pickup buffer) — **not** traffic-aware road routing (`ADR-011`).
- **Scalability Path:** Single-instance in-memory `SseEmitter` registry initially + indexed active-assignment lookup; optional future rider-to-order cache and **Redis Pub/Sub (`tracking:*`)** for cross-instance fan-out (note: Pub/Sub is **non-durable** — missed events or restarts always recover via fresh `snapshot`).
- **Requirements & ADRs:** `FR-038`–`FR-043`, `FR-068`–`FR-076`, `NFR-002`, `NFR-004`, `NFR-016`, `NFR-028`, `ADR-003`, `ADR-006`, `ADR-011`.

---

## 10. Deployment Architecture

![Deployment Architecture](../../diagrams/hld/07-deployment-architecture.svg)

- **Source:** [07-deployment-architecture.drawio](../../diagrams/hld/07-deployment-architecture.drawio) *(2280 × 1280, provider-neutral proposed state)*
- **Purpose:** Depicts future CI/CD delivery pipeline and provider-neutral cloud runtime topology without claiming provisioning or deployment has occurred.
- **Exposure Matrix:**

| Component | Port or Route | Exposure |
|---|---|---|
| Spring Boot | `8080` internally | Public through HTTPS TLS edge |
| PostgreSQL 17 | `5432` | **Private** (never exposed publicly) |
| Redis 7.4 | `6379` | **Private** (never exposed publicly) |
| Swagger UI | `/docs` | Public (read-only OpenAPI) |
| Evaluation actors | `/api/eval/actors` | Environment-controlled (disabled when flag off) |
| Health endpoint | `/actuator/health` | Limited public status (no details/secrets) |

- **Operational Essentials:** Environment-based config & secret management; persistent PG disk volume + recommended automated backups; Flyway migrations executed on startup; always-on background dispatch workers (`4` slots); structured redacted logs; HTTPS termination; SSE buffering disabled.
- **Hosting Platform Status (Provisional):** Verified Dec 2026 — **Railway** imposes a `15 min` hard max HTTP request cap (`5 min` idle), requiring SSE auto-reconnect + `snapshot` restoration for `20 min` deliveries; **Render** allows `100 min` max; a **Docker VPS** (e.g., DigitalOcean `2 vCPU / 4 GiB`, `~$24/mo` flat) provides full reverse-proxy timeout control. Final choice pending budget approval.
- **Requirements & ADRs:** `FR-087`–`FR-095`, `NFR-018`, `NFR-030`, `NFR-031`, `NFR-041`, `NFR-042`, `ADR-013`.

---

## 11. Communication Protocols

| Source | Destination | Protocol | Communication Type |
|---|---|---|---|
| Customer | Spring Boot | HTTPS REST | Synchronous |
| Restaurant | Spring Boot | HTTPS REST | Synchronous |
| Rider | Spring Boot | HTTPS REST | Synchronous |
| Customer tracking | Spring Boot | HTTPS SSE (`text/event-stream`) | Persistent streaming |
| Payment Provider | Spring Boot | Signed HTTPS webhook (`HMAC-SHA256`) | Event-driven |
| Spring Boot | PostgreSQL | JDBC / PostgreSQL protocol | Transactional |
| Spring Boot | Redis | Redis protocol (RESP) | Request-response |
| Spring Boot | AI Provider | HTTPS | Tool-calling workflow |
| Order Service | Dispatch Queue | PostgreSQL transaction | Durable enqueue |
| Dispatch Worker | Dispatch Queue | Database polling & claiming (`SKIP LOCKED`) | Asynchronous processing |
| Business modules | Tracking Module | In-process committed events | Event-driven |
| SSE Gateway | Customer | SSE stream | Server push |

*Distinction:* **Asynchronous business processing** decouples the restaurant HTTP `READY` request from rider matching across time; however, each individual database poll/claim executed *by* the background worker is a short **synchronous JDBC transaction** against PostgreSQL.

---

## 12. Data Ownership and Consistency

### 12.1 Source of Truth

| Information | Authoritative Source |
|---|---|
| User identity | PostgreSQL |
| Restaurant information | PostgreSQL |
| Rider capacity | PostgreSQL |
| Active assignments | PostgreSQL |
| Order status | PostgreSQL |
| Payment status | PostgreSQL |
| Offer expiration | PostgreSQL |
| Dispatch jobs | PostgreSQL |
| Latest rider location | Redis |
| Rider freshness (`< 60 s`) | Redis |
| Active SSE connections | Application memory |
| ETA | Derived from current coordinates (`Haversine`) |
| AI response | Derived from authorized backend order data |

### 12.2 Consistency Requirements

| Operation | Consistency | Enforcement Layer |
|---|---|---|
| Order creation | Strong transactional consistency | PG unique constraint (customer-scoped idempotency) + app fingerprint check |
| Payment confirmation | Strong transactional consistency | PG unique `event_id` + conditional update + app HMAC/replay validation |
| Assignment creation | Strong transactional consistency | PG partial unique index (active assignment/order) + row locks |
| Rider capacity allocation | Strong transactional consistency | PG `CHECK (0..capacity)` + `V5` `assignment_load` trigger (`P7001`/`P7002`, `ADR-015`) — Java never updates `active_orders` |
| Offer acceptance | Strong transactional consistency | PG TX locking `order → offer → rider` + `clock_timestamp()` TTL check |
| Order status transition | Strong transactional consistency | App state machine + PG conditional `UPDATE ... WHERE status = ...` |
| Rider location | Time-bounded freshness (`< 60 s`) | Redis `GEOADD` + `riders:last_seen` timestamp filter |
| Live tracking | Eventual delivery w/ snapshot recovery | Post-commit events + subscribe-then-snapshot + auto-reconnect |
| ETA | Best-effort heuristic estimate | In-process Haversine recalculation |
| Operational metrics | Eventual consistency | Micrometer counters/timers |

---

## 13. Failure Handling Strategy

| Failure Scenario | Detection | Immediate System Response | Recovery Mechanism | Preserved Consistency Constraint | Future Validation Method |
|---|---|---|---|---|---|
| PostgreSQL unavailable | JDBC timeout / health check fail | Reject operations needing durable writes (`503`) | Connection pool retries; orchestrator restarts/alerts | Zero lost/partial committed state | Fault-injection DB stop test |
| Redis unavailable | Redis timeout / exception | Reschedule rider discovery with backoff; keep order/payment APIs up | Auto-reconnect pool; retry jobs on recovery | PG assignments & capacity unaffected | Stop Redis during dispatch IT (`AC-11`) |
| Redis location data lost | Empty `GEOSEARCH` / missing `last_seen` | Exclude unverified riders; delay dispatch | Active riders rebuild latest coords within `5 s` via heartbeats | Stale/missing riders never assigned (`BR-11`) | Flush Redis & assert `5 s` repopulation |
| Worker crashes | Expired `claim_expires_at` lease | Work pauses briefly on stalled job | `Job Recovery` reclaims expired lease; stale owner blocked | Idempotent job handling; `<= 1` offer/assignment | Kill worker mid-job IT (`AC-11`) |
| Duplicate dispatch job | DB unique/state check | Skip duplicate offer creation | Complete redundant job cleanly | `<= 1` pending offer & `<= 1` active assignment | Inject duplicate jobs in IT (`AC-11`) |
| No rider available | Empty eligible candidate list | Keep order `READY`; reschedule w/ backoff | Periodic retry while order stays `READY`/uncancelled | No tight spin loop; only eligible riders offered | Saturation test (`300` orders / `100` riders) |
| Offer expires | `expires_at <= clock_timestamp()` | Reject late acceptance; mark `EXPIRED` | Exclude timed-out rider; reschedule next candidate | Expired offers never accepted (`BR-12`) | Boundary TTL accept test (`AC-04`) |
| Capacity becomes unavailable | `V5` trigger raises `SQLSTATE P7001` | Roll back acceptance TX; reject conflict (`409`) | Separate fresh TX rechecks eligibility / rejects offer & retries | `active_orders <= capacity` (`BR-08`, `ADR-015`) | `50`-way capacity race IT (`AC-06`) |
| Assigned rider goes offline | `last_seen >= 60 s` | Mark tracking `rider_offline` (stale); **do NOT auto-assign a 2nd rider** | Pre-pickup: monitor / admin review (proposed cancel); Post-pickup: ops escalation (no auto-reassign invented) | `<= 1` active assignment (`BR-07`, `AS-08`) | Silence assigned rider `>= 60 s` test (`AC-07`) |
| Payment replay | Unique `event_id` conflict | Acknowledge idempotently; skip side effects | None needed | Payment processed once (`BR-14`) | `100`-way webhook replay IT (`AC-09`) |
| AI provider unavailable | HTTP timeout / `5xx` / quota error | Return deterministic verified order summary or explicit unavailability | Timeout circuit isolation; retry on next user ask | Zero fabricated status/ETA (`BR-17`) | Mock AI outage test (`AC-10`) |
| SSE disconnects | IOException / timeout / proxy cap | Remove dead emitter from registry | Client reconnects (re-auths JWT) & restores `snapshot` | Authorized access only; no leak (`BR-16`, `NFR-016`) | Kill stream & reconnect test (`AC-08`) |
| Application restarts | Startup lifecycle / health probe | Drop in-memory SSE emitters | PG durable jobs & offers resume; Redis rebuilt by `5 s` pings; SSE clients reconnect | Zero lost orders, payments, or assignments | Restart app mid-burst test |

---

## 14. Scalability Strategy

**Grounded in Phase 03 Capacity Estimates:**

- Daily context: **`50,000 orders/day`** (`0.579` avg / `5.79` peak `10×` orders/s).
- Evaluation target: **`300 orders` in `120 s`**, **`100 riders`**, **`20 loc/s`**, **`100 HTTP RPS`** initial load-test target, **`4`** dispatch processing slots, **`200`** simultaneous assignment slots (`cap = 2`), **`300`** concurrent SSE streams (`9.6 MB` hyp.).
- City-peak assumptions: **`~4,063 HTTP RPS`** (`~5,282` w/ `+30%`; `98.45%` location + offer polling), **`7,500`** rounded SSE tracking target (`240 MB` hyp.).

**Future Evolution Path *(not yet implemented)*:**
1. Multiple stateless Spring Boot replicas behind a load balancer.
2. Independently scalable dispatch worker instances (`9+` slots at `10×` peak stress).
3. Shared cross-instance tracking fan-out via Redis Pub/Sub (`tracking:*`).
4. Managed PostgreSQL HA (primary + read replica, automated WAL backups, pooling proxy like PgBouncer).
5. Redis HA (Sentinel/Cluster) for geospatial discovery availability.
6. Geographical partitioning/sharding if rider density outgrows a single city cluster.
7. Dedicated message broker (e.g., RabbitMQ/Kafka) *only* if measured dispatch throughput justifies dual-write/outbox complexity.
8. Road-routing API (e.g., OSRM/Mapbox/Google Routes) behind the ETA interface if traffic-aware routing is required.

---

## 15. Security Architecture

Aligned directly with the Phase 02 [Access Control Matrix](../requirements/04-access-control-matrix.md):

- **JWT Authentication & RBAC:** Stateless Bearer JWT validation (`Spring Security 7.2.0` + `OAuth2 Resource Server`) enforcing `CUSTOMER`, `RESTAURANT`, `RIDER`, and `ADMIN` roles.
- **Resource Ownership (BOLA Prevention):** Service-layer checks verify `customer_id`, `restaurant_id`, and `rider_id` ownership on every order, offer, location, tracking, and AI support operation (`NFR-028`).
- **Payment Webhook Security:** Raw body `HMAC-SHA256` verification (`X-Signature`), timestamp freshness validation, constant-time `MessageDigest.isEqual()`, and unique `event_id` replay protection (`FR-027`–`FR-030`).
- **Input Validation & Secrets:** Jakarta Bean Validation on all DTOs; JWT keys, DB credentials, webhook secret, and AI API key supplied exclusively via environment variables (`NFR-031`).
- **Network Isolation & Management Endpoints:** PostgreSQL (`:5432`) and Redis (`:6379`) stay strictly private; `/actuator/health` exposes minimal status only; `/api/eval/actors` stays environment-gated (`NFR-030`).
- **Tracking & AI Safety:** No JWTs in URL query strings or logs (`fetch()` SSE header); AI tools are read-only, ownership-scoped by JWT (never trusting model-supplied identity), and hardened against prompt injection.
- **Optional Rate Limiting (`B3`) & Log Redaction:** Configurable edge/app rate limiting if adopted; redact tokens, secrets, payment internals, and unnecessary PII from structured logs.

---

## 16. Architectural Trade-offs

| Decision | Benefit | Trade-off |
|---|---|---|
| Modular monolith | Simple deployment, shared ACID TX | Shared application failure domain |
| PostgreSQL dispatch queue | Atomic `READY` + job enqueue, zero extra broker | Polling overhead & expired-lease cleanup |
| Redis GEO | Fast `2,000 RPS` writes & `GEOSEARCH` (`5 MB` vs. `11.52 GB/day`) | Extra dependency; ephemeral coordinates |
| SSE (`SseEmitter`) | Straightforward HTTP server push | Long-lived sockets & proxy max duration caps |
| Database locking (`READ COMMITTED`) | Strong multi-instance invariant guarantees | Potential row-lock contention under hotspots |
| Haversine ETA | Microsecond, zero-cost local calculation | Ignores actual road geometry & live traffic |
| Local SSE registry | Simple single-instance design | Cross-instance fan-out needs Redis Pub/Sub later |
| External AI provider | Native tool calling, zero local GPU | External latency, quotas, free-tier privacy caveat |
| `clock_timestamp()` TTL checks | Accurate after row-lock wait | Slight mental overhead vs. `NOW()` |
| Subscribe-before-snapshot SSE | Eliminates missed-update gap on connect | Small per-connection connect-time buffer |

---

## 17. Future Improvements

- Replace rider offer polling (`49%` of assumed city-peak HTTP) with push/SSE rider channels.
- Add Redis Pub/Sub cross-instance SSE fan-out and rider-to-order active assignment caching.
- Introduce Prometheus + Grafana dashboards for queue age, dispatch P95 latency, lock waits, and SSE counts.
- Plug in traffic-aware road routing (OSRM/Google Routes/Mapbox) behind the ETA interface.
- Explore bonus optimizations (`B1` order batching, `B2` surge-aware assignment, `B3` rate limiting) after core invariants are verified.

---

## 18. Technical Walkthrough Preparation

*(All answers describe the proposed architecture—no application implementation or benchmark claims are made.)*

1. **Explain the entire Tomato Live architecture:** Four layers inside one Spring Boot `4.2.1` modular monolith: API clients → embedded Spring Security/REST controllers → 14 business modules + async dispatch/runtime components → PostgreSQL 17 (authoritative data + durable `dispatch_jobs` queue), Redis 7.4 GEO (`riders:geo` / `riders:last_seen`), signed payment webhooks, and provisional Gemini AI tool-calling.
2. **Why choose a modular monolith?** Solo developer, tight deadline, single ACID DB boundary across `order`/`payment`/`dispatch`/`rider`, and modest evaluation load (`67.25–100 RPS`)—zero microservice network/saga overhead while preserving clean module seams.
3. **Why is PostgreSQL our source of truth?** Native ACID transactions, partial unique indexes, `CHECK` constraints, `FOR UPDATE SKIP LOCKED`, and `JSONB` give unbypassable enforcement of all 7 consistency invariants.
4. **Why use Redis GEO?** Location heartbeats + polling are `98.45%` of assumed city-peak HTTP (`2,000` loc RPS). Storing latest coords in Redis (`5 MB` vs. `11.52 GB/day` raw history) shields PostgreSQL WAL/IOPS while serving fast `GEOSEARCH` discovery.
5. **Why is the dispatch queue inside PostgreSQL?** Updating `orders.status = 'READY'` and inserting `dispatch_jobs` execute in **one atomic transaction**, eliminating dual-write message loss and extra broker ops for `2.5–58 attempts/s`.
6. **Why must dispatch happen asynchronously?** Decouples restaurant HTTP response from geospatial discovery and `30 s` offer waits; holding threads synchronously at `25 attempts/s` stress would block `750` threads instead of `4` processing slots.
7. **How is an order prevented from being assigned twice?** Transactional acceptance locks `order → offer → rider`, verifies zero existing active assignment, and PostgreSQL enforces a **partial unique index** allowing at most one active assignment per order.
8. **How is rider capacity enforced under concurrency?** When `delivery_assignments` is inserted inside the acceptance transaction, the PostgreSQL `assignment_load` trigger (`V5`, `ADR-015`) atomically increments `active_orders` only `WHERE enabled AND active_orders < capacity`, raising `P7001` to roll back on overflow — Java never updates `active_orders` directly.
9. **What happens when a rider accepts an expired offer?** Acceptance evaluates `expires_at > clock_timestamp()` *after* acquiring row locks (immune to lock-wait clock lag), rolls back, rejects acceptance, and lets expiration/retry select the next eligible rider.
10. **What happens when no eligible rider exists?** Order stays `READY` and the dispatch job is rescheduled with delayed backoff (`run_at = now + delay`) — zero busy waiting.
11. **What if the app crashes immediately after marking an order `READY`?** Both `READY` and the `dispatch_jobs` row committed together in PostgreSQL, so the durable job survives restart and is picked up on recovery.
12. **How does the system recover an abandoned dispatch job?** `Job Recovery` detects expired `claim_expires_at` leases via `FOR UPDATE SKIP LOCKED`, reclaims the job, and runs idempotently while preventing stale claim owners from committing conflicts.
13. **How are live tracking updates generated?** Riders ping every `5 s` → Redis GEO updates → in-process event looks up active assignments → Haversine ETA recalculates → SSE Gateway pushes `rider_location` + `eta_updated` to authorized customer subscribers (no pinned DB connection).
14. **How does SSE recover after disconnection?** Client reconnects (re-authenticating JWT via `fetch()` header), registers its buffer, receives an authoritative `snapshot`, drains newer buffered events, and resumes streaming (handling Railway's `15 min` cap transparently).
15. **How is an AI support response grounded in real business data?** `SupportService` uses authenticated, read-only, ownership-checked tools (`OrderSupportTools`) to fetch real order state/delays before calling Gemini; if the AI fails, a deterministic verified summary is returned.
16. **How would the architecture scale to city workload?** Scale stateless API replicas horizontally, dedicate dispatch worker instances (`9+` slots at `10×` stress), add Redis Pub/Sub (`tracking:*`) for SSE fan-out, move to managed HA PostgreSQL + Redis, and add a dedicated broker or road routing only when justified by real metrics.

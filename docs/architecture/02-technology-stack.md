# Tomato Live — Technology Stack Finalization

> [!NOTE]
> **Verification Date & Scope:** Technology versions and compatibility details were independently verified against official/authoritative documentation on **23 December 2026**. **No Spring Boot application, database schema, Dockerfiles, or business logic have been created in Phase 04.** Every decision below distinguishes **Accepted** baseline choices, **Provisional** choices (subject to competition-brief/budget verification), and **Optional** features.

> [!IMPORTANT]
> **Authoritative Source Note:** No standalone competition problem-statement file is currently present in the repository. Exact evaluation API contracts (e.g., `X-Signature` header format, `/api/eval/actors`, and whether a specific queue technology is mandated) remain flagged for verification against the original competition brief before Phase 05 implementation.

---

## 1. Introduction

This document finalizes a compatible, maintainable, concurrency-safe, and solo-developer-appropriate technology stack for **Tomato Live**—a city-scale real-time food delivery backend targeting ~`50,000 orders/day`, evaluation workloads of `300 orders` / `100 riders` / `120 s` (`100 HTTP RPS` target), and strict zero-violation correctness invariants (`NFR-020`–`NFR-026`).

---

## 2. Technology Selection Criteria

1. **Correctness & Concurrency Safety:** First-class ACID transactions, locking, constraints, and real-database integration testing to guarantee `0` duplicate assignments, `0` capacity violations, and idempotent order/payment handling.
2. **Solo-Developer Velocity & Deadline Fit:** Minimal operational surface area, cohesive tooling, and mature ecosystem for a single developer meeting the **27 December 2026** deadline.
3. **Compatibility & Stability:** Stable GA releases only (no snapshots, milestones, or RCs) with verified mutual compatibility across Spring Boot, Spring Security, Flyway, Springdoc, and Testcontainers.
4. **Maintainability & Debuggability:** Clear modular boundaries, imperative transactional semantics, readable SQL migrations, and straightforward profiling/troubleshooting.
5. **Capacity Alignment (Phase 03):** Right-sized for `100 HTTP RPS` / `4` dispatch slots / `300` tracking streams initially, with an explicit scale-out path toward `~4,063+` city-peak HTTP RPS and `7,500` tracking connections.
6. **Cost & Deployment Feasibility:** Zero unnecessary paid infrastructure; compatible with low-cost single-host or PaaS deployments.

---

## 3. Architectural Style

- **Problem Being Solved:** Structure 14 cohesive business capabilities cleanly for solo development while preserving strong ACID transaction boundaries and future extraction flexibility.
- **Alternatives Considered:** Traditional (layered/unstructured) monolith, Modular Monolith, Microservices, Serverless functions.

| Criterion | Traditional Monolith | **Modular Monolith** *(Selected)* | Microservices | Serverless |
|---|---|---|---|---|
| Solo-dev speed & deadline fit | High initially, degrades fast | **High** | Low (heavy ops overhead) | Medium-Low (cold starts, wiring) |
| Cross-module ACID transactions | Easy | **Easy (single DB, shared TX)** | Hard (Sagas / 2PC) | Hard |
| Deployment complexity | Single artifact | **Single artifact** | Many services, meshes, CI pipelines | Fragmented functions |
| SSE 20-min live tracking | Good | **Good (single stateful emitter registry)** | Complex fan-out | Poor (short execution limits) |
| Module boundary discipline | Weak | **Strong (package/module contracts)** | Enforced by network | Per-function |

- **Selected Technology:** **Modular Monolith** — single Spring Boot application organized into 14 business modules (conceptual only; no Java packages created in Phase 04):

| Module | Responsibility |
|---|---|
| `auth` | Authentication and JWT issuance/validation |
| `customer` | Customer management |
| `restaurant` | Restaurant management |
| `order` | Order lifecycle state machine and customer-scoped idempotency |
| `payment` | Payment webhook verification (`HMAC-SHA256`) and replay protection |
| `rider` | Rider profile, online status, and capacity tracking |
| `location` | 5-second rider location ingestion and Redis GEO discovery |
| `dispatch` | Asynchronous durable dispatch queue, 30-second offers, and assignments |
| `tracking` | Authorized SSE live tracking and Haversine ETA calculation |
| `support` | Grounded AI customer support, tool execution, and delay classification |
| `evaluation` | Environment-gated competition evaluation actor endpoints |
| `admin` | Operational monitoring, rider availability, and delay dashboards |
| `common` | Shared error models, utilities, correlation IDs, and domain exceptions |
| `config` | Security, datasource, Redis, scheduling, executor, and OpenAPI configuration |

- **Selection Rationale:** At `67.25–100 HTTP RPS` (evaluation) and `~5.79` peak orders/sec, distributed microservices introduce network latency, eventual-consistency headaches around assignment/capacity, and deployment friction with zero compensating benefit for a solo developer.
- **Advantages:** Atomic DB transactions across `order`/`payment`/`dispatch`/`rider`; simple debugging; single deployment artifact; clean extraction path if a module later demands independent scaling.
- **Limitations & Trade-offs:** Shared JVM memory/CPU fault domain; requires disciplined code-level encapsulation so modules do not bypass public service contracts.
- **Relevant Requirements:** `FR-001`–`FR-099`, `NFR-011`, `NFR-020`–`NFR-026`, `NFR-033`, `ADR-001`.
- **Future Validation:** Verify zero circular module dependencies via code review or ArchUnit/module boundary tests in Phase 06+.

---

## 4. Programming Language

- **Problem Being Solved:** Select a stable, strongly typed, LTS JVM runtime supporting modern concise syntax, exact decimal/time types, and scalable concurrency.
- **Alternatives Considered:** Java 17 LTS, Java 21 LTS, Java 25 LTS.

| Criterion | Java 17 LTS | **Java 21 LTS** *(Selected)* | Java 25 LTS *(Installed locally)* |
|---|---|---|---|
| LTS & ecosystem maturity | Mature (approaching older baseline) | **Industry standard LTS; broad library support** | Newest LTS (2025-10); newer tooling edge |
| Virtual Threads (Project Loom) | Absent | **Production GA** | GA (with ongoing refinements) |
| Spring Boot 4.2 support | Minimum supported | **First-class baseline** | Supported |
| Local machine status | Not installed | **Missing (install Temurin 21)** | Installed (`25.0.1`) |

- **Selected Technology:** **Java 21 LTS** (**Eclipse Temurin JDK 21**).
- **Intended Language Features:**
  - `record` — immutable DTOs, API payloads, value objects, tool results.
  - `enum` — order/payment/offer/assignment statuses, roles, delay classifications.
  - `interface` — module ports, `AiProvider` adapter abstraction, repository boundaries.
  - Collections (`List`, `Map`, `Set`) — immutable snapshots and bounded buffers.
  - `BigDecimal` — exact monetary arithmetic where currency decimals are formatted (alongside integer minor units per `AS-10`).
  - `Instant` & `Duration` — timezone-safe UTC timestamps, `30 s` offer TTL, `60 s` offline cutoff, webhook freshness checks.
  - `UUID` — opaque entity IDs, correlation IDs, idempotency references.
  - `ExecutorService` — bounded dispatch worker pools and concurrency test harnesses.
  - **Virtual threads** *(where beneficial)* — e.g., high-count I/O-bound HTTP/SSE/AI calls without bloating platform thread counts.
- **Critical Concurrency Caveat:** Virtual threads improve thread scalability for blocking I/O, **but do not replace bounded database connection pools (`HikariCP`), database transactions, row locking, or unique/check constraints**. Spinning up 1,000 virtual threads against a 10-connection pool simply queues at the pool.
- **Limitations & Trade-offs:** Requires installing Eclipse Temurin JDK 21 locally and setting `JAVA_HOME` (currently only JDK `25.0.1` is installed on the dev machine).
- **Relevant Requirements:** `NFR-001`–`NFR-011`, `NFR-033`, `ADR-007`.
- **Future Validation:** Verify `java -version` = `21.x` and `mvnw test` compiles cleanly on Temurin 21.

---

## 5. Backend Framework

- **Problem Being Solved:** Expose REST APIs, security filters, SSE streams, scheduled tasks, and transactional persistence cleanly on the JVM.
- **Alternatives Considered:** Spring Boot + Spring MVC, Spring Boot + Spring WebFlux.

| Criterion | **Spring Boot + Spring MVC** *(Selected)* | Spring Boot + Spring WebFlux |
|---|---|---|
| JPA / Hibernate / JDBC compatibility | **Native, imperative transactions** | Blocking JDBC breaks reactive event loops |
| Debugging & stack traces | **Linear, easy to trace** | Complex reactive operator traces |
| Concurrency & locking code | **Straightforward `@Transactional`** | Requires R2DBC + manual reactive TX |
| SSE support | **Supported (`SseEmitter`)** | Native (`Flux<ServerSentEvent>`) |
| Solo-dev velocity | **Highest** | Steep learning curve |

- **Selected Technology:** **Spring Boot `4.2.1`** + **Spring MVC** (`spring-boot-starter-webmvc`). *(Note: Spring Boot `4.2.1` is the latest verified stable release as of Nov/Dec 2026; runs on Spring Framework `7.1`, Spring Security `7.2.0`, Jakarta EE `11`.)*
- **Spring Boot 4.x Modularization Note (Verified):** Spring Boot 4 split monolithic auto-configuration into explicit starters—notably `spring-boot-starter-webmvc` (replacing `spring-boot-starter-web`), `spring-boot-starter-flyway` (explicitly required for migrations to run), `spring-boot-starter-security-oauth2-resource-server` (replacing deprecated `spring-boot-starter-oauth2-resource-server`), and `spring-boot-starter-webmvc-test`.
- **Advantages:** Seamless JPA/JDBC transaction sharing, mature security/OpenAPI ecosystem, clear stack traces, ample throughput for `100 RPS` eval (`300` SSE streams) with virtual threads/async SSE.
- **Limitations & Trade-offs:** Thread-per-request model requires care to avoid pinning threads during external AI calls or slow SSE writes (mitigated with timeouts, async emitters, and optional virtual threads).
- **Relevant Requirements:** `FR-001`–`FR-099`, `NFR-001`–`NFR-004`, `NFR-017`, `NFR-033`, `ADR-007`.
- **Future Validation:** Boot smoke test, MockMvc endpoint suite, and `100 HTTP RPS` / `300` SSE load test (Phase 08+).

---

## 6. Build Tool

- **Problem Being Solved:** Reproducible dependency resolution, compilation, testing, and packaging on any developer machine or CI runner.
- **Alternatives Considered:** Maven + Maven Wrapper (`mvnw`), Gradle + Gradle Wrapper.

| Criterion | **Maven + Wrapper** *(Selected)* | Gradle + Wrapper |
|---|---|---|
| Ecosystem predictability & Spring Boot BOM | **Declarative XML, very predictable** | Flexible Groovy/Kotlin DSL |
| Build script maintenance (solo dev) | **Simple, standard lifecycle** | More DSL/plugin version nuance |
| CI & Spring Initializr familiarity | **Standard default** | Standard option |
| Incremental build speed | Slightly slower | Faster on huge multi-module repos |

- **Selected Technology:** **Maven** with **Maven Wrapper (`mvnw` / `mvnw.cmd`)**.
- **Rationale:** Single-module modular monolith builds quickly in Maven with minimal configuration drift and deterministic Spring Boot `4.2.1` parent BOM management.
- **Limitations & Trade-offs:** More verbose XML than Gradle; incremental compilation gains of Gradle are negligible for a single-project backend.
- **Relevant Requirements:** `NFR-033`, `NFR-041`.
- **Future Validation:** `./mvnw verify` executes reproducibly without requiring a pre-installed global Maven binary.

---

## 7. Primary Database

- **Problem Being Solved:** Authoritative, durable, ACID-compliant system of record for orders, payments, idempotency, delivery offers, assignments, rider capacity, and durable dispatch jobs (`~350 MB/day`, `~127.75 GB/year` w/ 40% overhead; `~2.1 MB` per eval run).
- **Alternatives Considered:** PostgreSQL, MySQL, MongoDB.

| Criterion | **PostgreSQL 17** *(Selected)* | MySQL 8.x | MongoDB |
|---|---|---|---|
| ACID & strong consistency | **Gold standard** | Strong (InnoDB) | Multi-doc TX costlier |
| Partial unique indexes | **Native (`WHERE ...`)** | Not natively supported | Supported |
| `FOR UPDATE SKIP LOCKED` | **Native & battle-tested** | Supported (8.0+) | N/A (document locking differs) |
| Check constraints & JSONB | **Native `CHECK` + indexed `JSONB`** | `CHECK` (8.0.16+), JSON | Schema-less by default |
| Concurrency invariants (`BR-07`/`08`) | **Ideal** | Good | Weaker relational ergonomics |

- **Selected Technology:** **PostgreSQL 17** (Docker Hub rolling tag `postgres:17`, verified latest patch **`postgres:17.12`**; Alpine variant `postgres:17-alpine` available).
- **Authoritative Data Owned:** Orders, payments, payment events, order status history, delivery offers, delivery assignments, rider capacity counters, idempotency records, and durable dispatch jobs.
- **Required Capabilities:** ACID transactions, PK/FK constraints, unique constraints, **partial unique indexes** (e.g., at most one active assignment / one pending offer per order), `CHECK` constraints (e.g., `active_count >= 0 AND active_count <= max_capacity`), conditional `UPDATE`, row-level locking (`FOR UPDATE`), composite indexes, `FOR UPDATE SKIP LOCKED`, and `JSONB` for flexible event/audit metadata.
- **Limitations & Trade-offs:** Requires careful schema/index design and avoiding hot-path 5-second location writes (`2,000 RPS` city peak) so WAL/IOPS remain healthy (offloaded to Redis GEO).
- **Relevant Requirements:** `FR-009`–`FR-036`, `FR-047`–`FR-067`, `NFR-020`–`NFR-026`, `ADR-002`.
- **Future Validation:** Flyway migration checks, Testcontainers `PostgreSQLContainer` (`postgres:17.12`) concurrency tests, and `pg_total_relation_size` measurement.

---

## 8. Database Access and ORM

- **Problem Being Solved:** Balance fast entity CRUD productivity with exact SQL control for race-free capacity updates, queue claiming, and locking.
- **Alternatives Considered:** Spring Data JPA only, Spring JDBC only, MyBatis, **Spring Data JPA + Hibernate + Spring JDBC** *(Selected)*.

| Criterion | JPA Only | JDBC Only | MyBatis | **JPA + Hibernate + Spring JDBC** *(Selected)* |
|---|---|---|---|---|
| CRUD productivity | High | Low (boilerplate) | Medium | **High** |
| Explicit SQL / `SKIP LOCKED` / locking control | Awkward | Excellent | Good | **Excellent** |
| Stale cache risk on bulk/native updates | Present if careless | None | None | **Managed explicitly** |
| Learning curve (Spring stack) | Low | Low | Extra mapper XML | **Low** |

- **Selected Technology:** **Spring Data JPA + Hibernate ORM `7.4.x`** (managed by Spring Boot `4.2.1`) **+ Spring JDBC (`JdbcTemplate` / `JdbcClient`)** with **HikariCP** connection pooling (`min idle = 2`, `max = 10` initial target, `3 s` acquire timeout per Phase 03).
- **Usage Split:**
  - *JPA / Hibernate:* Standard entities, reads, CRUD, and simple lifecycle queries.
  - *Spring JDBC / Native SQL:* Atomic rider capacity reservation (`WHERE active_count < max_capacity`), `FOR UPDATE SKIP LOCKED` job claiming, contested conditional state transitions, explicit `SELECT ... FOR UPDATE` ordering, and operational reporting queries.
- **Shared Transaction & Stale Persistence-Context Rule:**
  - Both JPA and `JdbcTemplate` / `JdbcClient` share the same Spring-managed `DataSource` and `JpaTransactionManager`, so JDBC updates inside `@Transactional` join the **exact same database transaction**.
  - **Avoiding Stale State:** When JDBC or native SQL mutates rows also managed by Hibernate in the same transaction, execute JDBC updates **before** loading the entity, or flush JPA (`entityManager.flush()`), execute the SQL, and clear/refresh affected entities (`clearAutomatically = true` / `flushAutomatically = true` or `entityManager.clear()` / `refresh()`). Even better: isolate high-contention JDBC operations (e.g., job claiming, atomic capacity updates) into dedicated narrow transactions separate from ORM entity hydration.
- **Limitations & Trade-offs:** Two data-access styles demand strict discipline around transaction boundaries and flush/clear ordering.
- **Relevant Requirements:** `FR-012`, `FR-058`–`FR-060`, `FR-066`, `NFR-020`–`NFR-026`, `ADR-008`.
- **Future Validation:** Integration tests verifying rollback atomicity across JPA + JDBC calls in a single transaction and absence of stale entity reads.

---

## 9. Geospatial Location Storage

- **Problem Being Solved:** Handle high-frequency rider coordinates (`20 RPS` eval, `2,000 RPS` city peak) and fast nearest-rider radius discovery without hammering PostgreSQL (`5 MB` latest state vs. `11.52 GB/day` raw history).
- **Alternatives Considered:** Redis GEO, PostgreSQL PostGIS, MongoDB geospatial indexes.

| Criterion | **Redis GEO + Freshness Metadata** *(Selected)* | PostgreSQL PostGIS | MongoDB Geo |
|---|---|---|---|
| Write throughput (`2,000 RPS` ticks) | **In-memory, sub-ms** | Disk/WAL-heavy at scale | Extra DB system |
| Radius + distance-sorted query | **Native `GEOSEARCH`** | Richer spatial polygons | Good |
| Extra infra for solo dev | Redis already used for cache/optional pub/sub | Requires PostGIS extension | Adds NoSQL cluster |
| Authoritative ACID capacity checks | **No — delegate to PostgreSQL** | Yes | Weaker |

- **Selected Technology:** **Redis `7.4`** (rolling tag `redis:7.4-alpine`, verified latest patch **`redis:7.4.12-alpine`**) using **Redis GEO** plus separate freshness metadata.
- **Proposed Redis Structures (Logical Blueprint):**

| Key | Purpose |
|---|---|
| `riders:geo` | Geospatial index storing latest rider coordinates (`GEOADD`, `GEOSEARCH`) |
| `riders:last_seen` | Hash/sorted set tracking last valid heartbeat timestamp per rider (`< 60 s` check) |
| `ratelimit:*` | Optional rate-limiting counters (if bonus `B3` is enabled) |
| `tracking:*` | Optional multi-instance tracking pub/sub channels (future scale-out) |

- **Critical Operational Rules:**
  - **Argument Order Warning:** Redis `GEOADD` / `GEOSEARCH` expect **`longitude` before `latitude`** (`lon, lat`)—reversing them silently places riders in the wrong hemisphere/ocean!
  - **Discovery ≠ Eligibility:** Presence inside `riders:geo` **never** alone qualifies a rider. Eligibility requires: (1) fresh heartbeat in `riders:last_seen` (`age < 60 s`), (2) geographical radius match (`GEOSEARCH` ordered `ASC` by distance, configurable `5 km` default), (3) authoritative remaining capacity in **PostgreSQL** (`active_count < max_capacity`), and (4) not previously rejected/excluded for the current retry attempt.
  - **Redis Failure / Data Loss Recovery:** Redis is ephemeral for discovery—PostgreSQL remains authoritative for riders, assignments, and capacity. If Redis temporarily fails or restarts empty: (a) mark discovery temporarily degraded/retry with backoff while keeping order/payment/tracking APIs alive, (b) active riders automatically repopulate `riders:geo` and `riders:last_seen` within `5 seconds` on their next location heartbeat, and (c) optionally warm/fallback to rider table last-known snapshot only if explicitly implemented later.
- **Limitations & Trade-offs:** Redis GEO uses spherical Mercator geohash approximation (not road routing); stale members remain in `riders:geo` unless filtered by `riders:last_seen` or periodically pruned.
- **Relevant Requirements:** `FR-038`–`FR-045`, `FR-052`, `NFR-002`, `NFR-006`, `NFR-007`, `NFR-010`, `ADR-003`.
- **Future Validation:** Testcontainers Redis GEO integration tests verifying `lon/lat` order, `60 s` staleness filtering, and empty-Redis repopulation.

---

## 10. Message Queue (Durable Dispatch Queue)

- **Problem Being Solved:** Decouple order `READY` updates from asynchronous rider matching and retries, surviving worker crashes and duplicate processing without losing jobs.
- **Alternatives Considered:** **PostgreSQL-backed durable job queue**, Redis Streams, RabbitMQ, Apache Kafka.

| Criterion | **PostgreSQL Job Queue** *(Selected)* | Redis Streams | RabbitMQ | Kafka |
|---|---|---|---|---|
| Atomic `READY` + enqueue TX | **Yes (single ACID TX)** | No (dual-write window!) | No (dual-write window!) | No (dual-write window!) |
| Extra broker infra to deploy | **None** | Already present (less durable) | Extra container | Heavy cluster/KRaft ops |
| Throughput fit (`2.5–25/s` eval, `57.87/s` city stress) | **Ample (`4`–`9` slots)** | High | High | Massive overkill |
| Crash recovery & retries | **`SKIP LOCKED` + `claim_expires_at`** | PEL + `XCLAIM` | Ack/DLX | Offset replay |
| Competition brief check | *Verify brief permits DB queue* | *Illustrative alt in Phase 03* | N/A | N/A |

- **Selected Technology:** **PostgreSQL-backed durable job queue** using `FOR UPDATE SKIP LOCKED` + **Spring Scheduling** and a **bounded `ExecutorService`** (`4` initial processing slots per Phase 03).
- **Revision of Earlier Proposal:** This decision **supersedes** the illustrative Redis Streams baseline from Phase 03 (`01-capacity-estimation.md`). The Phase 03 Redis Streams calculation (`100,000 × 500 B = 50 MB` + `5 MB = 55 MB`) is preserved there as a historical illustrative alternative. **Verification Note:** Confirm against the original competition brief that a database-backed durable asynchronous queue satisfies `M4` (if the brief mandates Redis Streams/RabbitMQ/Kafka specifically, flag and adjust before Phase 05).
- **Estimated Dispatch Workload (from Phase 03):**

| Metric | Estimated Value |
|---|---:|
| Initial evaluation dispatch rate | `2.5 jobs/sec` |
| Average dispatch attempt rate (`2×` retries) | `5/sec` |
| Stress scenario (`10×` attempts/order) | `25 attempts/sec` |
| Initial processing concurrency | `4 slots` (`100 ms` active work, `70%` target util) |

- **Transactional Enqueue Guarantee:** Transitioning an order to `READY` and inserting the dispatch job row execute inside **one PostgreSQL transaction**, completely eliminating the dual-write failure window where an order becomes `READY` but its queue message is never published (transactional outbox pattern achieved natively).
- **Required Queue Capabilities:** Durable `PENDING` / `PROCESSING` / `COMPLETED` / `FAILED` states, `run_at` scheduled retry timestamps (backoff), `retry_count`, `claim_expires_at` & `claimed_by` lease metadata, concurrent claiming via `FOR UPDATE SKIP LOCKED`, worker crash recovery (reclaiming expired leases), idempotent consumer checks, terminal dead-letter/failed-job status, periodic cleanup/retention, and queue depth/lag monitoring.
- **Claim-Then-Process Discipline & Duplicate Execution Safety:**
  - Claiming transaction executes `SELECT ... FOR UPDATE SKIP LOCKED`, sets `status = 'PROCESSING'`, `claimed_by`, and `claim_expires_at`, and **commits immediately** before any Redis GEO lookup or offer creation executes outside the claiming transaction.
  - Because a slow worker's lease (`claim_expires_at`) may expire and allow another worker to reclaim the job, **duplicate execution is always possible**. Handlers must therefore remain **idempotent**, validate claim ownership token before updating job state, and rely on PostgreSQL partial unique indexes (`<= 1` pending offer, `<= 1` active assignment).
  - **Non-Blocking Rule:** Rider selection happens asynchronously outside the HTTP request thread, and **workers never sleep for the 30-second offer TTL**.
- **Limitations & Trade-offs:** Polling adds minor DB read overhead; not suited for `100,000+ msg/sec` event streaming (far above Tomato Live's `5–58 attempts/sec`).
- **Relevant Requirements:** `FR-047`–`FR-065`, `NFR-003`, `NFR-005`, `NFR-012`–`NFR-014`, `NFR-017`, `ADR-004`.
- **Future Validation:** Multi-worker (`10` threads) `SKIP LOCKED` claiming test + simulated crash/expired-lease recovery test (`AC-11`).

---

## 11. Concurrency Control

- **Problem Being Solved:** Enforce all 7 zero-violation invariants (`NFR-020`–`NFR-026`) under simultaneous requests, retries, and future multi-instance scaling.
- **Alternatives Considered:** Java `synchronized`, `ReentrantLock`, Optimistic locking (`@Version`), Pessimistic locking (`FOR UPDATE`), Atomic conditional SQL updates, DB unique/check constraints, Distributed locks (Redis/Redisson).

| Problem | Proposed Protection |
|---|---|
| Duplicate order creation | Customer-scoped idempotency unique constraint |
| Same key with different payload | Stored request payload fingerprint validation |
| Multiple active assignments | Partial unique index on active assignment per order |
| Rider capacity violations | Atomic conditional `UPDATE` (`WHERE active_count < max_capacity`) |
| Duplicate payment event | Unique constraint on provider event identifier |
| Multiple pending offers | Partial unique index on `PENDING` offer per order |
| Expired offer acceptance | Database-time check (`expires_at > NOW()`) in accept transaction |
| Duplicate queue claiming | `FOR UPDATE SKIP LOCKED` + lease/claim ownership validation |
| Cancellation vs. acceptance race | Consistent lock acquisition ordering (lock order row first) |
| Duplicate delivery completion | Conditional state transition (`WHERE status = 'PICKED_UP'`) |
| Duplicate capacity release | Idempotent assignment closure (`WHERE capacity_released = false`) |
| Worker crash | Expiring claims (`claim_expires_at`) and recoverable jobs |

- **Selected Technology:** **Database-enforced concurrency control** — PostgreSQL **`READ COMMITTED`** initial isolation level combined with explicit row locking (`FOR UPDATE`), atomic conditional updates, unique/partial-unique/check constraints, idempotency keys, and consistent lock ordering (e.g., always `order` → `offer` → `rider` to prevent deadlocks).
- **Why JVM Locks Are Insufficient:** `synchronized` and `ReentrantLock` protect only a single JVM heap and provide **zero** correctness guarantees across multiple horizontally scaled app instances or crash/restart boundaries. Distributed Redis locks add extra lease/split-brain failure modes that PostgreSQL transactions handle natively.
- **Disclaimer:** This strategy defines the *design*; correctness is **not guaranteed** until the exact transaction SQL is implemented and verified under concurrent PostgreSQL tests (`G1`).
- **Relevant Requirements:** `FR-011`–`FR-013`, `FR-030`, `FR-056`–`FR-060`, `FR-065`–`FR-067`, `NFR-020`–`NFR-026`, `ADR-005`.
- **Future Validation:** Parallel `ExecutorService` + `CountDownLatch` Testcontainers PostgreSQL suite (`50`–`100` concurrent attempts per scenario).

---

## 12. Real-Time Communication

- **Problem Being Solved:** Push authorized live rider location, order status, and dynamic ETA updates (`300` eval streams; `7,500` city-peak target) to customers with low latency (`P95 <= 1 s` target).
- **Alternatives Considered:** Server-Sent Events (SSE), WebSocket, HTTP polling.

| Criterion | **SSE (`SseEmitter`)** *(Selected)* | WebSocket | HTTP Polling |
|---|---|---|---|
| Communication direction | **Server → Client (exact fit)** | Bidirectional (unneeded) | Pull-only |
| Protocol & proxy compatibility | **Plain HTTP (`text/event-stream`)** | Upgrade handshake needed | Plain HTTP |
| Native browser reconnect | Built-in (`EventSource`) / fetch-stream | Manual | Polling loop |
| Overhead at `300–7,500` conns | **Low** | Medium | High wasted requests |

- **Selected Technology:** **Server-Sent Events (SSE)** via Spring MVC **`SseEmitter`** on `GET /api/orders/{id}/track` returning `Content-Type: text/event-stream`.
- **Proposed Event Types:** `snapshot`, `order_status`, `rider_assigned`, `rider_location`, `eta_updated`, `rider_offline`, `delivered`, `cancelled`.
- **Lifecycle & Resilience Rules:**
  - Verify JWT + order ownership (`BR-16`) **before** registering the emitter.
  - Immediately emit `snapshot` (current order status, assignment if present, latest coordinates, ETA) upon connection.
  - Send periodic heartbeat comments (e.g., `: ping\n\n` every `15–30 s`) to defeat idle proxy timeouts.
  - Reconnect restores state from authoritative backend snapshot (`NFR-016`).
  - Handle slow/disconnected clients with bounded buffering/send timeouts and clean removal from the emitter registry on completion, timeout, or IO error.
  - Emit terminal event (`delivered` or `cancelled`) and close the emitter cleanly (`FR-076`).
  - Emit events **after transaction commit** (`@TransactionalEventListener` / after-commit hook) so clients never observe rolled-back state; never pin DB connections while streaming.
- **Single-Instance vs. Multi-Instance Fan-Out:** Initial single-instance deployment uses an in-memory `ConcurrentHashMap`-backed emitter registry; future multi-instance scale-out adds **Redis Pub/Sub (`tracking:*`)** to broadcast events across API replicas.
- **Browser JWT Authentication Constraint (Important):** Native browser `EventSource` cannot attach custom `Authorization: Bearer <jwt>` headers, and **access tokens must never be placed in query strings or logs**. Strategy:
  - *API / CLI / Evaluator / Non-browser clients:* Standard `Authorization: Bearer <jwt>` header.
  - *Browser tracking clients:* Use **`fetch()` streaming** (`ReadableStream` parsing `text/event-stream` chunks with `Authorization: Bearer <jwt>` header) or an `HttpOnly`, `Secure`, `SameSite` session cookie if a browser UI is later introduced—keeping tokens completely out of URLs and access logs.
- **Limitations & Trade-offs:** Unidirectional only; subject to reverse-proxy max HTTP duration caps (e.g., Railway `15 min` hard limit — see Section 20).
- **Relevant Requirements:** `FR-068`–`FR-076`, `NFR-004`, `NFR-016`, `NFR-028`, `ADR-006`.
- **Future Validation:** Integration tests for BOLA denial, `snapshot` emission, heartbeat, reconnect, terminal closure, and `300`-client load test.

---

## 13. Authentication and Authorization

- **Problem Being Solved:** Authenticate API callers, enforce RBAC across 4 roles (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), prevent BOLA, and support evaluator actor bootstrapping without unnecessary identity-provider bloat.
- **Selected Technology:** **Spring Security `7.2.0`** + **Spring OAuth2 Resource Server** (`spring-boot-starter-security`, `spring-boot-starter-security-oauth2-resource-server`) + **JWT** (`JwtEncoder` / `JwtDecoder`) + **RBAC** + **service-level resource ownership authorization** + **Jakarta Bean Validation**.
- **Scope Discipline:** Prioritizes required `/api/eval/actors` bootstrapping and evaluator-compatible signed JWT generation/validation (with claim validation, expiration, issuer/audience where applicable, and BCrypt only if password login exists). **Out of scope unless mandated by brief:** user registration flows, password reset, external OAuth/OIDC IdP, or refresh-token infrastructure.
- **Security Controls:** Method-level `@PreAuthorize` for role gates; explicit service-layer ownership checks (`customer_id`, `restaurant_id`, `rider_id`) preventing BOLA (`NFR-028`); environment-flag gating on `/api/eval/actors` (`NFR-030`); JWT signing keys injected strictly via environment variables, never committed to Git; consistent `401`/`403` error responses.
- **Relevant Requirements:** `FR-001`–`FR-008`, `FR-069`, `FR-078`, `FR-087`–`FR-088`, `NFR-027`, `NFR-028`, `NFR-030`–`NFR-032`, `ADR-009`.
- **Future Validation:** MockMvc / Security test suite covering missing/expired/invalid JWT, role mismatches, cross-user BOLA attempts (`AC-13`), and disabled `/api/eval/actors` (`AC-15`).

---

## 14. Payment Verification

- **Problem Being Solved:** Cryptographically verify asynchronous payment webhooks (`POST /api/payments/webhook`), prevent forgery/tampering/replays, and guarantee idempotent state updates.
- **Selected Technology:** **Java Cryptography Architecture (JCA)** — **`javax.crypto.Mac`** (`HmacSHA256`), **`SecretKeySpec`**, **`MessageDigest.isEqual()`** (constant-time comparison), **`Instant`**, and **`HexFormat`** (zero extra third-party crypto dependency).
- **Expected Signature Contract *(verify exact format against competition brief)*:**
  - Header: `X-Signature: t=<timestamp>,v1=<signature>`
  - Signed payload: `<timestamp>.<raw request body>`
- **10-Step Verification Pipeline:**
  1. Preserve the **exact raw request body bytes** (never parse, normalize, pretty-print, or reserialize before verification).
  2. Parse `t` and `v1` from `X-Signature` header (reject malformed/missing).
  3. Validate timestamp freshness window against `Instant.now()` to block old replays.
  4. Compute `HMAC-SHA256(webhookSecret, timestamp + "." + rawBody)` via `Mac` / `SecretKeySpec` and encode with `HexFormat`.
  5. Compare computed signature vs. `v1` using constant-time `MessageDigest.isEqual()`.
  6. Parse & validate event payload schema and required fields.
  7. Verify target order exists and paid amount/currency match expected order total (`AS-10`).
  8. Enforce replay protection / idempotency via unique `event_id` DB constraint.
  9. Apply payment confirmation transactionally inside PostgreSQL.
  10. Reject illegal/duplicate transitions (e.g., late payment on `CANCELLED` order logs for reconciliation without reviving order).
- **Secret Handling:** Load evaluation webhook secret solely from environment variable; never log raw secrets or commit credentials.
- **Relevant Requirements:** `FR-026`–`FR-036`, `NFR-023`, `NFR-029`, `ADR-005`.
- **Future Validation:** Unit + integration tests for valid signature, tampered body, stale timestamp, missing header, wrong amount, late post-cancel webhook, and `100` concurrent replay requests (`AC-02`, `AC-09`, `AC-14`).

---

## 15. AI Integration

- **Problem Being Solved:** Answer customer questions about their own order naturally while remaining 100% grounded in verified backend order state (`BR-17`, `NFR-015`).
- **Alternatives Considered:** Spring AI, Direct Gemini API adapter (`com.google.genai:google-genai`), Direct OpenAI API, Local models, Rule-based only.

| Criterion | Spring AI | **Direct Gemini Adapter** *(Selected — Provisional)* | Direct OpenAI | Local Model | Rule-Based Only |
|---|---|---|---|---|---|
| Free-tier accessibility (solo dev) | Depends on provider | **Available (Google AI Studio free tier)** | Typically paid credits | Heavy RAM/GPU | Free |
| Dependency footprint | Extra framework abstraction | **Lean SDK (`google-genai:2.12.0`)** | Small HTTP/SDK | Huge model files | Zero |
| Function calling support | Good | **Native tool declarations & AFC** | Native | Varies | N/A |
| Privacy trade-off | Depends on provider | *Free tier may improve Google models* | Paid = no train | Local private | Local private |

- **Selected Technology (Provisional):** **Gemini API** via dedicated Java adapter (`com.google.genai:google-genai:2.12.0`, Java 17+, verified December 2026). Current free-tier-accessible Gemini models include **Gemini 4 Hydrogen**, **3.8 Flash**, and **Flash-Lite** variants *(exact model name configurable via env var because model catalogs evolve; note free-tier data-usage trade-off — never send secrets or unnecessary PII)*.
- **Alternative if Unavailable/Quota-Limited:** Swap `AiProvider` implementation cleanly to an OpenAI-compatible HTTP adapter (`java.net.http.HttpClient`) or deterministic rule-based template summary without touching `SupportService`.
- **Proposed Conceptual Components:** `SupportController`, `SupportService`, `AiProvider` (port), `GeminiAdapter`, `OrderSupportTools`, `DelayClassifier`, `GroundingValidator`.
- **Authorized Read-Only Tools:** `getOrderStatus()`, `getDeliveryDetails()`, `getEstimatedArrival()`, `getDispatchHistory()`, `getDelayReason()`.
- **Security & Grounding Guardrails:**
  - Customer identity comes strictly from the authenticated JWT context on the backend—**never** from model-generated tool arguments.
  - Every tool enforces order ownership checks (`order.customer_id == authenticatedCustomerId`).
  - Strictly read-only, narrowly scoped tool queries (zero unrestricted SQL/DB access).
  - Prompt-injection resistance (treat user messages as untrusted data; system instructions forbid overriding scope).
  - Grounding validation ensures status/location/ETA values match verified tool output; **no hallucinated fields**.
  - On provider timeout/failure/rate-limit, return deterministic factual order summary from `OrderSupportTools` (`FR-084`).
- **Proposed Delay Classifications:** `PAYMENT_PENDING`, `RESTAURANT_PREPARATION`, `NO_AVAILABLE_RIDER`, `RIDER_ACCEPTANCE_TIMEOUT`, `RIDER_OFFLINE`, `DELIVERY_DELAY`, `UNKNOWN`.
- **Relevant Requirements:** `FR-077`–`FR-086`, `NFR-015`, `NFR-028`, `NFR-032`, `ADR-012`.
- **Future Validation:** Mocked `AiProvider` tests for grounding, cross-customer denial (`AC-13`), prompt-injection cases, and outage fallback (`AC-10`).

---

## 16. ETA Calculation

- **Problem Being Solved:** Compute dynamic pickup/delivery ETA during active assignments without external paid routing API latency or rate limits.
- **Alternatives Considered:** Haversine heuristic, OSRM (self-hosted), Google Maps Routes API, Mapbox Directions API, ML-based ETA.

| Criterion | **Haversine Heuristic** *(Selected)* | OSRM | Google Maps / Mapbox | ML ETA |
|---|---|---|---|---|
| External cost / API key | **Zero** | Self-hosted RAM/disk | Paid per request | Data + training |
| Latency | **Microseconds (in-process)** | Local HTTP ms | Network + quota | Model serving |
| Road/traffic accuracy | Approximate | Road geometry | High (live traffic) | High with history |
| Solo-dev & deadline fit | **Best** | Heavy map data ops | Billing/key setup | Out of scope |

- **Selected Technology:** **Haversine-based heuristic ETA** with configurable estimation parameters.
- **Preliminary Parameters:** Earth radius $R = 6{,}371\text{ km}$, average speed $v = 25\text{ km/h}$, road distance multiplier $m = 1.3$, pickup buffer $b = 2\text{ min}$.
- **Formula (great-circle distance):**

$$a = \sin^2\!\left(\frac{\Delta\phi}{2}\right) + \cos\phi_1 \cos\phi_2 \sin^2\!\left(\frac{\Delta\lambda}{2}\right), \quad d_{\text{geo}} = 2R \arcsin\!\left(\sqrt{a}\right)$$

$$d_{\text{road}} = d_{\text{geo}} \times m, \quad t_{\text{travel}} = \left(\frac{d_{\text{road}}}{v}\right) \times 60\text{ min}$$

- **Verified Example:**
  - Geographical distance $d_{\text{geo}} = 5\text{ km}$.
  - Estimated road distance: $5 \times 1.3 = \mathbf{6.5\text{ km}}$.
  - Travel time: $(6.5 / 25) \times 60 = \mathbf{15.6\text{ minutes}}$ *(excludes any separately applicable pickup or preparation buffer; adding the `2 min` pickup buffer gives `17.6 min`)*.
- **Stage Awareness:**
  - *Before `PICKED_UP`:* `rider → restaurant` + `pickup buffer (2 min)` + `restaurant → customer`.
  - *After `PICKED_UP`:* `rider → customer` (remaining delivery leg only).
- **Limitations:** Great-circle approximation scaled by `1.3` does **not** account for one-way streets, bridges, rivers, real-time traffic, or weather. Behind an interface, external routing APIs can be plugged in later if required.
- **Relevant Requirements:** `FR-072`–`FR-074`, `AS-09`, `ADR-011`.
- **Future Validation:** Unit tests verifying known coordinate pairs, zero-distance edge case, pre- vs. post-pickup leg calculations, and configurable parameter overrides.

---

## 17. Database Migration

- **Problem Being Solved:** Version, audit, and deterministically apply PostgreSQL schema, constraints, partial unique indexes, and seed/reference changes across local, test, and deployed environments.
- **Alternatives Considered:** Flyway, Liquibase, Hibernate `ddl-auto=update/create`.

| Criterion | **Flyway (SQL-first)** *(Selected)* | Liquibase | Hibernate `ddl-auto` |
|---|---|---|---|
| Native PostgreSQL SQL (`SKIP LOCKED`, partial indexes, `CHECK`) | **Full, direct SQL control** | Supported via SQL/XML | Poor / incomplete |
| Auditability & reviewability | **Plain versioned `.sql` files** | XML/YAML/SQL | No history |
| Spring Boot 4 integration | **`spring-boot-starter-flyway`** | Starter available | Risky in prod |

- **Selected Technology:** **Flyway `12.11.x`** (managed by Spring Boot `4.2.1`) using **`spring-boot-starter-flyway`** + **`org.flywaydb:flyway-database-postgresql`**, with Hibernate set to **`spring.jpa.hibernate.ddl-auto=validate`**.
- **Critical Spring Boot 4 Requirement (Verified):** In Spring Boot `4.x`, `flyway-core` alone does **not** auto-configure migrations—**`spring-boot-starter-flyway` must be declared explicitly**, and since Flyway 10+, PostgreSQL requires **`flyway-database-postgresql`**.
- **Provisional Future Migration Layout** *(not created in Phase 04)*:
  ```text
  src/main/resources/db/migration/
  ├── V1__create_actor_tables.sql
  ├── V2__create_order_tables.sql
  ├── V3__create_payment_tables.sql
  ├── V4__create_dispatch_tables.sql
  ├── V5__create_assignment_tables.sql
  ├── V6__create_idempotency_tables.sql
  └── V7__create_indexes_and_constraints.sql
  ```
- **Relevant Requirements:** `NFR-020`–`NFR-026`, `NFR-033`, `ADR-010`.
- **Future Validation:** Clean boot against empty Testcontainers PostgreSQL 17 verifying all migrations apply and Hibernate `validate` succeeds.

---

## 18. API Documentation

- **Problem Being Solved:** Expose accurate, interactive OpenAPI 3 documentation at `/docs` (`ENG`, `FR-089`, `NFR-034`).
- **Selected Technology:** **Springdoc OpenAPI `3.3.0`** (`org.springdoc:springdoc-openapi-starter-webmvc-ui:3.3.0`, verified aligned with Spring Boot `4.2.0` baseline; bundles Swagger-Core `3.0.0` and Swagger-UI `5.36.0`).
- **Endpoints:**
  - Interactive UI: `GET /docs` (configured via `springdoc.swagger-ui.path=/docs`).
  - OpenAPI JSON spec: `GET /v3/api-docs`.
- **Documentation Scope:** Bearer JWT security scheme, request/response DTO examples, required headers (`Idempotency-Key`, `X-Signature`), Bean Validation constraints, standard error codes, payment webhook example, environment-gated evaluation endpoint docs, and SSE testing instructions (`curl -N` / `fetch` note).
- **Relevant Requirements:** `FR-089`, `NFR-034`.
- **Future Validation:** Confirm `GET /docs` and `GET /v3/api-docs` render all endpoints cleanly without startup conflicts on Spring Boot `4.2.1`.

---

## 19. Testing

- **Selected Testing Stack:**

| Category | Technology | Role |
|---|---|---|
| Unit testing | **JUnit Jupiter** *(Spring Boot 4 BOM)* | Domain logic, ETA, HMAC, state-machine unit tests |
| Mocking | **Mockito** | Isolating `AiProvider`, clocks, collaborators |
| API slice testing | **MockMvc** (`spring-boot-starter-webmvc-test`) | HTTP status codes, validation, security filters |
| Full integration | **Spring Boot Test** | End-to-end context, transactions, Flyway |
| PostgreSQL integration | **Testcontainers `2.0.5`** (`testcontainers-postgresql`) | Real PostgreSQL `17.12` constraints/locks/SQL |
| Redis integration | **Testcontainers Redis** (`com.redis:testcontainers-redis` or `GenericContainer`) | Real Redis `7.4.12-alpine` `GEOADD`/`GEOSEARCH` |
| Concurrency execution | **`ExecutorService`** | Parallel worker/client simulation |
| Simultaneous start | **`CountDownLatch`** | Maximizing race-condition overlap |
| Async assertions | **Awaitility `4.3.0`** | Verifying asynchronous dispatch & expiry |
| Manual API testing | **Postman** | Interactive endpoint & webhook checks |
| Load testing | **k6** | `100 HTTP RPS` & SSE connection verification |
| Workload simulator | **Java simulator** (`G2`) | `100` riders / `200–300` orders synthetic runs |
| Build verification | **Maven Surefire & Failsafe** | Separating fast unit vs. Testcontainers IT suites |

- **Planned Concurrency Test Scenarios:**

| Scenario | Concurrent Attempts | Required Result |
|---|---:|---|
| Duplicate order creation | `100` | Exactly `1` order persisted |
| Duplicate webhook processing | `100` | Exactly `1` business effect |
| Same offer / order acceptance | `50` | Exactly `1` active assignment |
| Rider capacity enforcement | `50` | `0` capacity violations |
| Queue job claiming (`SKIP LOCKED`) | `10` workers | Safe concurrent processing, no stranded jobs |
| Delivery completion capacity release | `20` | Exactly `1` capacity release |

- **Why Real PostgreSQL (Not H2):** In-memory H2 does not accurately emulate PostgreSQL partial unique indexes, `FOR UPDATE SKIP LOCKED`, MVCC `READ COMMITTED` row-lock contention, or exact SQL dialect behavior. Testing concurrency against H2 creates false confidence.
- **Note on Testcontainers `2.0.5`:** Legacy JUnit 4 support is removed; use `org.testcontainers:testcontainers-junit-jupiter`, `org.testcontainers:testcontainers-postgresql`, and `org.testcontainers.postgresql.PostgreSQLContainer`.
- **Relevant Requirements:** `FR-096`, `FR-097`, `NFR-020`–`NFR-026`, `NFR-039`, `NFR-040`, `AC-01`–`AC-16`, `ADR-014`.

---

## 20. Monitoring and Observability

- **Selected Technology:** **SLF4J + Logback**, **Spring Boot Actuator**, **Micrometer**, and **MDC-based request/dispatch correlation IDs**. *(Prometheus & Grafana remain **Optional** for later operational expansion.)*
- **Proposed Metrics:** Order creation count, dispatch attempts, dispatch processing latency (`READY` → offer), queue depth/oldest pending job age, expired offers, successful assignments, online riders, active SSE tracking connections, rejected payment webhook count, AI provider failure/fallback count.
- **Health Endpoint:** `GET /actuator/health` (public minimal liveness/readiness status only; detailed `env`, `beans`, `metrics`, `configprops` endpoints kept **protected or disabled** publicly).
- **Log Hygiene:** Never log Bearer JWTs, passwords, webhook secrets, API keys, raw signed secrets, payment sensitive fields, or unnecessary customer PII.
- **Relevant Requirements:** `FR-036`, `FR-086`, `FR-094`, `FR-095`, `NFR-018`, `NFR-036`–`NFR-038`.

---

## 21. Containerization and CI/CD

- **Selected Technology:** **Docker**, **Docker Compose**, **Git**, **GitHub**, **GitHub Actions**.
- **Proposed Local Service Ports** *(verify free locally before Phase 05 startup)*:

| Service | Default Port |
|---|---:|
| Spring Boot app | `8080` |
| PostgreSQL 17 | `5432` |
| Redis 7.4 | `6379` |

- **Initial Local Development Workflow:**
  1. Run PostgreSQL (`postgres:17.12`) via Docker.
  2. Run Redis (`redis:7.4.12-alpine`) via Docker.
  3. Run Spring Boot directly from **IntelliJ IDEA** (fast iteration/debug).
  4. Test APIs with **Postman** (and Swagger UI `/docs`).
  5. Inspect PostgreSQL with **DBeaver**.
  6. Inspect Redis with **Redis Insight**.
  7. Containerize the Spring Boot application with a multi-stage `Dockerfile` and add GitHub Actions CI (`mvnw verify`) in later phases.
- **Relevant Requirements:** `NFR-041`, `NFR-042`, `ADR-013`.

---

## 22. Deployment Platform Selection

*Status: **Provisional** — no paid platform selected or provisioned without explicit approval.*

Official platform documentation checked **23 December 2026**:

| Platform | Persistent Service / Sleep | HTTP Timeout & SSE Behavior | Approx. Monthly Cost (2 vCPU / 4 GB class) | Notes |
|---|---|---|---|---|
| **Railway** *(Candidate)* | Always-on on Hobby/Pro; limited free trial | **15 min hard max HTTP duration**; **5 min inactivity timeout**; SSE supported | Base `$5/mo` Hobby + metered (`$10/GB` RAM, `$20/vCPU`, `$0.05/GB` egress) | Heartbeats prevent 5-min idle drop, **cannot prevent 15-min hard cap** → requires SSE reconnect + `snapshot`! |
| **Render** *(Alternative)* | Free tier **sleeps after 15 min idle**; paid always-on | **100 min max HTTP duration**; supports SSE with `X-Accel-Buffering: no` | `$25/mo` Pro workspace + fixed instances (`~$25/mo` for 1 CPU/2 GB) | Higher base cost; generous 100-min stream cap |
| **DigitalOcean Droplet** *(VPS Candidate)* | Always-on | **Full control** (reverse proxy `proxy_read_timeout`, `proxy_buffering off`) | **`$24/mo`** flat (2 vCPU, 4 GiB, 80 GB SSD, 4 TB transfer) | Predictable flat pricing; self-managed OS/TLS/backups |
| **AWS EC2 (`t3.medium`)** | Always-on | Full control | `~$30.37/mo` *(US East)* + EBS & egress extra | Best AWS ecosystem; extra billing items |
| **GCP VM (`e2-medium`)** | Always-on | Full control | `~$24.46/mo` *(us-central1)* + Disk & egress extra | Cost-effective shared-core; extra billing items |

- **SSE 20-Minute Tracking Finding:** Because **Railway enforces a 15-minute maximum HTTP request duration**, a `20-minute` customer tracking subscription **will disconnect at least once** on Railway even with `15 s` heartbeats. **Design mandate:** Clients must automatically reconnect on stream close and receive a fresh `snapshot` event restoring latest status, location, and ETA (`NFR-016`). Always disable compression and proxy buffering (`X-Accel-Buffering: no`) on `/api/orders/{id}/track`.
- **Recommendation:** Keep hosting **provisional** between **Railway** (fastest Git/Docker deploy for competition, with SSE auto-reconnect) and a **DigitalOcean-class Docker VPS** (predictable `$24/mo`, zero 15-min SSE cap) pending budget approval and live SSE verification.

---

## 23. Final Technology Stack

| Layer / Capability | Selected Technology | Verified Version / Tag | Status |
|---|---|---|---|
| Language / Runtime | Java LTS (Eclipse Temurin) | `21` LTS | **Accepted** *(install locally)* |
| Architecture | Modular Monolith (`14` modules) | — | **Accepted** (`ADR-001`) |
| Backend Framework | Spring Boot + Spring MVC | `4.2.1` *(Spring 7.1, Jakarta EE 11)* | **Accepted** (`ADR-007`) |
| Build Tool | Maven + Maven Wrapper | Managed (`mvnw`) | **Accepted** |
| Primary Database | PostgreSQL | `17` (`postgres:17.12`) | **Accepted** (`ADR-002`) |
| ORM / Data Access | Spring Data JPA + Hibernate + Spring JDBC | Hibernate `7.4.x` (Boot BOM) | **Accepted** (`ADR-008`) |
| Connection Pool | HikariCP | Boot `4.2.1` BOM (`min 2 / max 10`) | **Accepted** |
| Database Migration | Flyway + `flyway-database-postgresql` | `12.11.x` (Boot BOM) | **Accepted** (`ADR-010`) |
| Geospatial Storage | Redis GEO + Freshness Metadata | `7.4` (`redis:7.4.12-alpine`) | **Accepted** (`ADR-003`) |
| Durable Dispatch Queue | PostgreSQL Job Queue (`SKIP LOCKED`) | Built on PG 17 | **Accepted** (`ADR-004`) |
| Dispatch Execution | Spring Scheduling + Bounded `ExecutorService` | `4` initial slots (Java 21 / Boot 4.2) | **Accepted** |
| Concurrency Control | PG TX (`READ COMMITTED`), locks, constraints | Built on PG 17 | **Accepted** (`ADR-005`) |
| Real-Time Tracking | SSE (`SseEmitter`) | Spring MVC (`4.2.1`) | **Accepted** (`ADR-006`) |
| Auth & Authorization | Spring Security + OAuth2 Resource Server + JWT + RBAC | Spring Security `7.2.0` | **Accepted** (`ADR-009`) |
| Input Validation | Jakarta Bean Validation | Boot `4.2.1` BOM | **Accepted** |
| Payment Verification | JCA `HMAC-SHA256` (`Mac`, `MessageDigest.isEqual`) | JDK 21 built-in | **Accepted** |
| AI Integration | Gemini API via Java adapter (`google-genai`) | `2.12.0` | **Provisional** (`ADR-012`) |
| ETA Calculation | Haversine Heuristic (`R=6371 km`, `25 km/h`, `1.3×`, `2 min`) | Pure Java | **Accepted** (`ADR-011`) |
| API Documentation | Springdoc OpenAPI + Swagger UI (`/docs`) | `3.3.0` | **Accepted** |
| Logging & Observability | SLF4J + Logback + Actuator + Micrometer + MDC | Boot `4.2.1` BOM | **Accepted** |
| Optional Monitoring | Prometheus + Grafana | — | **Optional** |
| Testing | JUnit Jupiter, Mockito, MockMvc, Spring Boot Test, Testcontainers, Awaitility | TC `2.0.5`, Awaitility `4.3.0` | **Accepted** (`ADR-014`) |
| API & Load Testing | Postman, k6, Java Simulator (`G2`) | Latest stable | **Accepted / Good-to-Have** |
| Containerization & CI/CD | Docker, Docker Compose, Git, GitHub, GitHub Actions | Docker `29.6.1`, Compose `v5.1.4` | **Accepted** (`ADR-013`) |
| Documentation & Diagrams | Markdown, Draw.io (`hediet.vscode-drawio`) | VS Code `1.151.1` / `1.24.0` | **Accepted** |
| Developer Tooling | IntelliJ IDEA, DBeaver, Redis Insight | Local dev tools | **Accepted** |
| Deployment Hosting | Railway or Docker VPS (e.g., DigitalOcean) | — | **Provisional** |

---

## 24. Spring Initializr Configuration (Planned — Not Generated)

| Field | Value |
|---|---|
| Project | Maven |
| Language | Java |
| Spring Boot | **`4.2.1`** *(verified latest stable)* |
| Group | `tech.omslabs` |
| Artifact | `tomato-live` |
| Name | `tomato-live` |
| Package | `tech.omslabs.tomatolive` |
| Packaging | Jar |
| Configuration | YAML (`application.yml`) |
| Java | `21` |

**Planned Core Dependencies (with verified Spring Boot 4 artifact IDs):**

- `spring-boot-starter-webmvc` *(replaces legacy `spring-boot-starter-web`)*
- `spring-boot-starter-security`
- `spring-boot-starter-security-oauth2-resource-server` *(replaces deprecated `spring-boot-starter-oauth2-resource-server`)*
- `spring-boot-starter-data-jpa`
- `spring-boot-starter-jdbc` *(explicitly declare if `JdbcClient`/`JdbcTemplate` auto-config needed cleanly)*
- `org.postgresql:postgresql` (`runtime`)
- `spring-boot-starter-data-redis`
- `spring-boot-starter-validation`
- `spring-boot-starter-flyway` *(mandatory in Spring Boot 4 for migrations to execute!)*
- `org.flywaydb:flyway-database-postgresql` *(mandatory Flyway 10+ PostgreSQL module)*
- `spring-boot-starter-actuator`
- `spring-boot-starter-test`, `spring-boot-starter-webmvc-test`, `spring-boot-starter-security-test` (`test`)
- `spring-boot-testcontainers`, `org.testcontainers:testcontainers-junit-jupiter`, `org.testcontainers:testcontainers-postgresql` (`test`)

**Additional Planned Dependencies:**

- `org.springdoc:springdoc-openapi-starter-webmvc-ui:3.3.0`
- `com.redis:testcontainers-redis` (`test`, or `GenericContainer`)
- `org.awaitility:awaitility` (`test`, managed `4.3.0` in Boot BOM)
- `com.google.genai:google-genai:2.12.0` *(provisional AI adapter)*
- Optional: `spring-boot-devtools` (`runtime`, `optional`)
- **Excluded initially:** **Lombok** (avoid annotation-processor friction with Java 21/records/Boot 4; use Java `record`s and explicit constructors).

---

## 25. Development Environment Verification (Actual Windows Host)

Verified directly on the local Windows machine on **23 December 2026** (distinguishing sandboxed vs. host checks):

| Component | Observed Status | Evidence / Notes |
|---|---|---|
| System RAM | **PASS (`15.91 GB`)** | Host CIM query (`Win32_ComputerSystem`) |
| Git | **PASS (`2.50.1.windows.1`)** | `C:\Program Files\Git\cmd\git.exe` |
| VS Code CLI | **PASS (`1.151.1`, x64)** | Includes `hediet.vscode-drawio-1.24.0` |
| WSL 2 | **PASS (Stopped)** | `WSL 2.5.10.0`, Kernel `6.6.87.2-1`; `Ubuntu-24.04` (v2, Stopped), `docker-desktop` (v2, Stopped) |
| Java / `javac` | **VERSION MISMATCH** | `java 25.0.1` & `javac 25.0.1` (`C:\Program Files\Java\jdk-25`); **`JAVA_HOME` unset**; **JDK 21 LTS NOT installed** |
| Docker Client & Compose | **PASS (Installed)** | Docker `29.6.1`, Docker Compose `v5.1.4` |
| Docker Daemon / Engine | **STOPPED** | `dockerDesktopLinuxEngine` pipe not found; Docker Desktop is not currently running |
| `hello-world`, `postgres:17`, `redis:7.4-alpine` | **NOT VERIFIED / BLOCKED** | Blocked because Docker Desktop daemon is stopped; start Docker Desktop and pull images manually |

**Manual Remediation Instructions (No System Changes Executed):**
1. Install **Eclipse Temurin JDK 21 LTS** (e.g., `winget install EclipseAdoptium.Temurin.21.JDK` or from [adoptium.net](https://adoptium.net/)), set `JAVA_HOME` to the JDK 21 path, and prepend `%JAVA_HOME%\bin` to `PATH`.
2. Start **Docker Desktop**, then verify:
   ```powershell
   docker info
   docker run --rm hello-world
   docker pull postgres:17.12
   docker pull redis:7.4.12-alpine
   docker image ls
   ```

---

## 26. Technical Walkthrough Preparation

1. **Why Java 21?** LTS stability, native `record`s/`Instant`/`Duration`/`BigDecimal`, GA virtual threads for I/O scalability, and first-class Spring Boot `4.2.1` support (local machine needs Temurin 21 installed alongside JDK 25).
2. **Why Spring MVC instead of WebFlux?** JPA/Hibernate, Flyway, and JDBC rely on blocking JDBC semantics; Spring MVC gives clean `@Transactional` reasoning, simpler debugging, full Springdoc OpenAPI `3.3.0` support, and adequate `SseEmitter` throughput for `100 RPS` / `300` SSE streams.
3. **Why modular monolith?** Solo developer under a tight deadline; single ACID DB boundary across `order`/`payment`/`dispatch`/`rider`; zero microservice network/saga overhead; clean 14-module separation allows future extraction if warranted.
4. **Why PostgreSQL?** Industry-grade ACID guarantees, partial unique indexes (one active assignment / one pending offer), `CHECK` constraints (capacity), `FOR UPDATE SKIP LOCKED`, and `JSONB` metadata.
5. **Why Redis GEO?** Phase 03 shows location updates + polling are `98.45%` of city-peak HTTP (`2,000 RPS` location ticks). Keeping latest coordinates in Redis (`5 MB` vs. `11.52 GB/day` raw history) offloads heavy write churn from PostgreSQL while giving fast `GEOSEARCH` discovery.
6. **Why PostgreSQL-backed dispatch queue?** Updating order status to `READY` and inserting the dispatch job happen inside **one atomic DB transaction** (no dual-write loss window), with zero extra broker infrastructure and ample headroom for `2.5–58 attempts/s`.
7. **Why avoid Kafka initially?** Kafka excels at `100k+ msg/sec` multi-consumer log retention; at `5–58` dispatch attempts/sec with a solo developer and tight deadline, Kafka adds cluster ops and dual-write outbox complexity with zero benefit.
8. **Why combine JPA and JDBC?** JPA minimizes boilerplate for CRUD; Spring JDBC/native SQL gives exact control over `FOR UPDATE SKIP LOCKED`, atomic conditional capacity updates (`WHERE active < max`), and locking order within the shared Spring transaction.
9. **Why use SSE instead of WebSocket?** Live tracking is strictly server-to-client over plain HTTP (`text/event-stream`), matching `GET /api/orders/{id}/track` without WebSocket upgrade complexity; `fetch()` streaming keeps JWTs out of URLs.
10. **Why database-enforced concurrency?** JVM locks (`synchronized`/`ReentrantLock`) only protect one JVM instance. PostgreSQL row locks, partial unique indexes, `CHECK` constraints, and atomic conditional updates enforce invariants safely across multiple instances and restarts.
11. **Why Flyway?** Plain versioned PostgreSQL SQL migrations support partial unique indexes, `CHECK` constraints, and repeatable CI/Testcontainers validation with Hibernate locked to `validate` (explicitly using `spring-boot-starter-flyway` + `flyway-database-postgresql` on Boot 4).
12. **Why Testcontainers?** Concurrency guarantees (`SKIP LOCKED`, partial unique indexes, `READ COMMITTED` locking) behave differently in H2 than PostgreSQL; Testcontainers `2.0.5` runs tests against real `postgres:17.12` and `redis:7.4.12-alpine`.
13. **Why Haversine-based ETA?** Zero external routing cost, microsecond in-process latency, and explicit configurable parameters (`R=6371 km`, `25 km/h`, `1.3×`, `2 min` pickup buffer); `5 km` → `15.6 min` travel time (`17.6 min` w/ pickup).
14. **How are AI responses grounded in actual data?** `SupportService` passes JWT-authenticated, read-only `OrderSupportTools` (enforcing ownership) to Gemini (`google-genai`), constrains responses to tool outputs, classifies delays via `DelayClassifier`, and falls back deterministically if the provider fails.
15. **What happens when Redis fails?** PostgreSQL stays authoritative for orders, assignments, and capacity. Dispatch temporarily pauses/retries with backoff; active riders automatically repopulate `riders:geo` and `riders:last_seen` within `5 seconds` once Redis recovers.
16. **What happens when a dispatch worker crashes?** Because jobs remain durable in PostgreSQL with expiring leases (`claim_expires_at`), another worker reclaims the stalled job via `FOR UPDATE SKIP LOCKED` and executes idempotently without duplicating offers or assignments.

# Tomato Live — Architecture Decision Records (ADRs)

> [!NOTE]
> All ADRs below were authored and version-verified on **23 December 2026** as part of Phase 04 — Technology Stack Finalization. Decisions marked **Accepted** govern Phase 05+ design and implementation unless superseded by a later ADR or contradicted by the original competition brief (not yet stored in this repository). **No implementation or benchmarking has occurred yet.**

## ADR Index

| ID | Decision | Status | Supersedes / Notes |
|---|---|---|---|
| [ADR-001](#adr-001-modular-monolithic-architecture) | Modular Monolithic Architecture | Accepted | — |
| [ADR-002](#adr-002-postgresql-as-primary-database) | PostgreSQL as Primary Database | Accepted | — |
| [ADR-003](#adr-003-redis-geo-for-rider-discovery) | Redis GEO for Rider Discovery | Accepted | — |
| [ADR-004](#adr-004-postgresql-backed-dispatch-queue) | PostgreSQL-Backed Dispatch Queue | Accepted | Supersedes illustrative Redis Streams baseline in Phase 03 |
| [ADR-005](#adr-005-database-enforced-assignment-consistency) | Database-Enforced Assignment Consistency | Accepted *(amended by ADR-015)* | — |
| [ADR-006](#adr-006-server-sent-events-for-tracking) | Server-Sent Events for Tracking | Accepted | — |
| [ADR-007](#adr-007-java-21-and-spring-boot) | Java 21 and Spring Boot | Accepted | Requires local JDK 21 installation |
| [ADR-008](#adr-008-spring-data-jpa-and-jdbc) | Spring Data JPA and JDBC | Accepted | — |
| [ADR-009](#adr-009-jwt-and-role-based-authorization) | JWT and Role-Based Authorization | Accepted | — |
| [ADR-010](#adr-010-flyway-database-migrations) | Flyway Database Migrations | Accepted | — |
| [ADR-011](#adr-011-haversine-based-eta-estimation) | Haversine-Based ETA Estimation | Accepted | — |
| [ADR-012](#adr-012-ai-support-through-authorized-function-calling) | AI Support Through Authorized Function Calling | Provisional | Provider/model configurable via env var |
| [ADR-013](#adr-013-docker-based-deployment) | Docker-Based Deployment | Accepted | Hosting platform provisional |
| [ADR-014](#adr-014-testcontainers-based-integration-testing) | Testcontainers-Based Integration Testing | Accepted | — |
| [ADR-015](#adr-015-trigger-based-rider-capacity-accounting) | Trigger-Based Rider Capacity Accounting | Accepted *(Phase 07)* | Supersedes Java-side capacity `UPDATE`s in Phase 06 draft |

---

## ADR-001: Modular Monolithic Architecture

- **Status:** Accepted
- **Context:** Tomato Live must coordinate 14 cohesive capabilities (auth, customer, restaurant, order, payment, rider, location, dispatch, tracking, support, evaluation, admin, common, config) under a solo developer and a **27 December 2026** deadline. Phase 03 estimates show evaluation load of `67.25–100 HTTP RPS` (`2.5 orders/s`) and city-peak order creation of `5.79 orders/s`. Strict invariants span `order`, `payment`, `dispatch`, and `rider`.
- **Decision:** Build a single Spring Boot **Modular Monolith** structured into 14 isolated business modules communicating via clear public interfaces/services inside one deployable JAR and one primary ACID database.
- **Alternatives Considered:**
  1. *Traditional unstructured monolith:* Fast start, high coupling risk across lifecycle/dispatch/support code.
  2. *Microservices:* Strong physical isolation but introduces network failure modes, distributed sagas for order/assignment consistency, multi-service CI/CD, and heavy solo-dev overhead.
  3. *Serverless functions:* Poor fit for `20-minute` SSE tracking connections, warm DB pools, and recurring background dispatch sweeps.
- **Rationale:** Matches transactional consistency needs (atomic `READY` + dispatch enqueue, atomic assignment + capacity reservation), eliminates distributed coordination overhead, and delivers fast solo iteration while preserving future module extraction seams.
- **Positive Consequences:** Single artifact to build/test/deploy; shared ACID transactions; trivial local debugging; clean separation of concerns.
- **Negative Consequences:** Shared CPU/memory fault domain; module boundaries rely on engineering discipline (not network walls); scaling one hot module independently requires future extraction or replica partitioning.
- **Related Requirements:** `FR-001`–`FR-099`, `NFR-011`, `NFR-020`–`NFR-026`, `NFR-033`.
- **Validation Strategy:** Enforce explicit package boundaries and verify absence of circular dependencies during Phase 06+ reviews and automated architecture tests (e.g., ArchUnit if adopted).

---

## ADR-002: PostgreSQL as Primary Database

- **Status:** Accepted
- **Context:** Authoritative records (orders, items, payments, payment events, order history, offers, assignments, rider capacity, idempotency keys, and dispatch jobs) require strict durability, ACID semantics, and zero-violation concurrency guarantees (`~350 MB/day`, `~127.75 GB/year` w/ 40% overhead; `~2.1 MB` per evaluation run).
- **Decision:** Use **PostgreSQL 17** (`postgres:17.12`) as the single authoritative relational system of record.
- **Alternatives Considered:**
  1. *MySQL 8.x:* Capable relational DB, but lacks native partial unique indexes (`CREATE UNIQUE INDEX ... WHERE ...`) needed for clean single-active-assignment / single-pending-offer enforcement.
  2. *MongoDB:* Flexible documents, weaker ergonomics for multi-entity relational invariants, joins, `CHECK` constraints, and `FOR UPDATE SKIP LOCKED` job queues.
- **Rationale:** PostgreSQL uniquely combines ACID transactions, native partial unique indexes, `CHECK` constraints, row-level locks, `FOR UPDATE SKIP LOCKED`, composite indexing, and `JSONB` metadata in one proven open-source engine.
- **Positive Consequences:** Strong schema-level enforcement of all 7 invariants; zero-extra-broker durable dispatch queue support; straightforward backup/recovery and inspection via DBeaver.
- **Negative Consequences:** High-frequency `5-second` rider coordinate writes (`2,000 RPS` city peak) would bloat WAL and disk I/O if stored directly in OLTP tables—requiring offload to Redis GEO (`ADR-003`).
- **Related Requirements:** `FR-009`–`FR-036`, `FR-047`–`FR-067`, `NFR-020`–`NFR-026`.
- **Validation Strategy:** Apply Flyway SQL migrations on clean `postgres:17.12` Testcontainers instances, exercise constraint violations under concurrency, and measure table/index growth with `pg_total_relation_size`.

---

## ADR-003: Redis GEO for Rider Discovery

- **Status:** Accepted
- **Context:** Phase 03 showed rider location heartbeats + polling generate **`98.45%`** (`4,000 / 4,063.08 RPS`) of assumed city-peak HTTP traffic (`20 RPS` location in evaluation, `2,000 RPS` at `10,000` peak riders). Permanently retaining raw updates takes `11.52 GB/day` (`4.205 TB/year`), whereas latest rider state requires only **`5 MB`** (`500 B × 10,000`)—a **`2,304×` reduction**.
- **Decision:** Use **Redis `7.4`** (`redis:7.4.12-alpine`) with **Redis GEO** (`riders:geo` via `GEOADD` / `GEOSEARCH`) paired with separate freshness metadata (`riders:last_seen`), while keeping **PostgreSQL authoritative** for assignments and rider capacity.
- **Alternatives Considered:**
  1. *PostgreSQL PostGIS:* Rich spatial queries and transactional joins, but exposes the OLTP database to intense `20–2,000 RPS` write churn, WAL bloat, and `~95.1` avg active connections at city peak.
  2. *MongoDB Geospatial:* Introduces a second heavy persistent database for a `5 MB` hot index.
- **Rationale:** Sub-millisecond in-memory writes and distance-sorted radius discovery (`GEOSEARCH`) eliminate OLTP write stress and isolate hot ephemeral location state from durable transactional state.
- **Positive Consequences:** Massive write offload from PostgreSQL; fast nearest-rider lookups; reusable optional keys for rate limiting (`ratelimit:*`) and multi-instance tracking Pub/Sub (`tracking:*`).
- **Negative Consequences:** Ephemeral state (repopulated within `5 s` on heartbeats after restart/failure); Mercator approximation (not road routing); requires careful **`longitude, latitude`** argument ordering and explicit `riders:last_seen` filtering (`< 60 s`) because `GEO` keys do not expire individual members automatically.
- **Related Requirements:** `FR-038`–`FR-045`, `FR-052`, `NFR-002`, `NFR-006`, `NFR-007`, `NFR-010`.
- **Validation Strategy:** Testcontainers `redis:7.4.12-alpine` integration tests covering `lon/lat` ordering, `60 s` stale rider exclusion, PostgreSQL capacity cross-check, and empty-Redis recovery behavior.

---

## ADR-004: PostgreSQL-Backed Dispatch Queue

- **Status:** Accepted — **Supersedes** the illustrative Redis Streams dispatch queue baseline referenced in Phase 03 (`docs/architecture/01-capacity-estimation.md`).
- **Context:** When a restaurant marks an order `READY`, dispatch must execute asynchronously outside the HTTP thread (`BR-06`), recover safely from worker crashes (`NFR-012`), handle duplicate deliveries idempotently (`NFR-013`), and support bounded retries without blocking workers for the `30 s` offer TTL. Phase 03 estimates show modest throughput: `2.5 jobs/s` initial evaluation, `5 attempts/s` average, `25 attempts/s` eval stress (`4` slots), and `57.87 attempts/s` city-peak stress (`9` slots).
- **Decision:** Implement a **PostgreSQL-backed durable dispatch job queue** using `FOR UPDATE SKIP LOCKED`, expiring lease claims (`claim_expires_at`), `run_at` retry backoff scheduling, Spring Scheduling, and a bounded `ExecutorService` (`4` initial slots).
- **Alternatives Considered:**
  1. *Redis Streams (illustrative Phase 03 alternative):* Fast, but creates a **dual-write window** between updating `orders.status = 'READY'` in PostgreSQL and publishing to Redis Streams unless paired with a separate outbox table anyway. Less durable under Redis memory pressure/restart.
  2. *RabbitMQ:* Solid broker, adds an extra container, deployment cost, monitoring, and dual-write outbox complexity for `5–58 attempts/s`.
  3. *Apache Kafka:* Designed for `100k+ msg/s` multi-consumer log replay; severe operational overkill for this workload and solo timeline.
- **Rationale:** Inserting the dispatch job row inside the **exact same PostgreSQL transaction** as the `READY` order transition guarantees atomic, zero-loss enqueue (transactional outbox without a separate relay broker). `FOR UPDATE SKIP LOCKED` enables safe multi-worker claiming and lease-based crash recovery with zero extra infrastructure. *(Pending check: verify against the original competition brief that a DB-backed durable queue satisfies `M4`.)*
- **Positive Consequences:** Eliminates dual-write failure windows; zero extra message broker to deploy/maintain; full SQL visibility into queue depth/retries/failures; ACID durability across restarts.
- **Negative Consequences:** Periodic polling adds minor DB read overhead; lease expiry can trigger duplicate handler execution (requiring idempotent consumers + claim ownership checks + unique constraints); not suitable for massive high-throughput streaming (`100k+ msg/s`).
- **Related Requirements:** `FR-047`–`FR-065`, `NFR-003`, `NFR-005`, `NFR-012`–`NFR-014`, `NFR-017`.
- **Validation Strategy:** Testcontainers integration tests with `10` concurrent workers claiming jobs via `SKIP LOCKED`, simulated mid-job worker crash + expired-lease recovery (`AC-11`), duplicate message injection, and non-blocking `READY` latency benchmark.

---

## ADR-005: Database-Enforced Assignment Consistency

- **Status:** Accepted
- **Context:** Tomato Live enforces strict zero-violation invariants (`NFR-020`–`NFR-026`): at most one active assignment per order, rider capacity never exceeded, idempotent order creation and webhook processing, unexpired offer acceptance, legal state transitions, and exactly-once capacity release.
- **Decision:** Enforce all consistency invariants in **PostgreSQL** under initial isolation level **`READ COMMITTED`**, using explicit pessimistic row locks (`FOR UPDATE`), unique and partial unique indexes, `CHECK` constraints, DB clock checks (`clock_timestamp() < expires_at`), consistent lock ordering (`order` → `offer` → `rider`), and trigger-enforced rider capacity accounting (see **`ADR-015`** amendment).
- **Alternatives Considered:**
  1. *JVM `synchronized` / `ReentrantLock`:* Fails across multiple app instances and process restarts.
  2. *Optimistic locking (`@Version`) alone:* Works for low contention, but creates retry storms on hot contested rider capacity or simultaneous acceptances unless paired with explicit constraints/retries.
  3. *Distributed locks (Redis/Redisson):* Adds extra lease-expiry, clock-skew, and split-brain edge cases unnecessary when PostgreSQL owns the authoritative state.
- **Rationale:** Database-level constraints and conditional atomic writes act as the unbypassable last line of defense regardless of app instance count, worker retries, or race timing.
- **Positive Consequences:** Correct across single and multi-instance deployments; eliminates check-then-act races; straightforward to prove via real PostgreSQL concurrency tests.
- **Negative Consequences:** Requires disciplined SQL design, strict lock ordering to prevent deadlocks, and explicit DB transaction boundaries (no external HTTP/SSE/sleep calls inside locks).
- **Related Requirements:** `FR-011`–`FR-013`, `FR-030`, `FR-056`–`FR-060`, `FR-065`–`FR-067`, `NFR-020`–`NFR-026`.
- **Validation Strategy:** Multi-threaded `ExecutorService` + `CountDownLatch` Testcontainers PostgreSQL suite (`100` duplicate orders, `100` duplicate webhooks, `50` concurrent offer accepts, `50` capacity race attempts, `20` duplicate completions).

---

## ADR-006: Server-Sent Events for Tracking

- **Status:** Accepted
- **Context:** Live delivery tracking (`GET /api/orders/{id}/track`) pushes server-originated order status, rider coordinates, and ETA updates to authorized customers (`300` eval streams; `7,500` city-peak target; `20 min` avg duration).
- **Decision:** Use **Server-Sent Events (SSE)** over standard HTTP (`Content-Type: text/event-stream`) implemented via Spring MVC **`SseEmitter`**, emitting an immediate `snapshot` upon connect, periodic heartbeat comments, after-commit notifications, bounded slow-client cleanup, and terminal `delivered`/`cancelled` closure. Start with an in-memory emitter registry (single instance); add Redis Pub/Sub (`tracking:*`) if scaling horizontally.
- **Alternatives Considered:**
  1. *WebSocket:* Bidirectional complexity unnecessary for server-to-client delivery updates; harder proxy/upgrade debugging.
  2. *Short HTTP polling:* Wastes bandwidth/requests and increases tail propagation latency relative to push events.
- **Rationale:** Exact directional match for live tracking over standard HTTP without upgrade handshakes; straightforward `fetch()` streaming with `Authorization: Bearer <jwt>` keeps tokens out of URL query strings/logs (unlike native browser `EventSource` header limits).
- **Positive Consequences:** Simple protocol and tooling (`curl -N`, `fetch`); clean initial snapshot and reconnect recovery; low overhead for `300–7,500` streams without pinning DB connections.
- **Negative Consequences:** Unidirectional only; reverse-proxy limits (e.g., Railway `15 min` hard HTTP cap) force client reconnect + `snapshot` restoration during `20 min` deliveries; requires `X-Accel-Buffering: no` and compression disabled on SSE routes.
- **Related Requirements:** `FR-068`–`FR-076`, `NFR-004`, `NFR-016`, `NFR-028`.
- **Validation Strategy:** Integration tests for BOLA denial (`AC-13`), initial snapshot, heartbeat emission, forced disconnect + reconnect restoration, terminal event closure (`AC-08`), and `300`-client SSE load testing.

---

## ADR-007: Java 21 and Spring Boot

- **Status:** Accepted
- **Context:** Need a stable, strongly typed, LTS runtime and mature web/security/data ecosystem compatible with verified 2026 dependencies.
- **Decision:** Standardize on **Java 21 LTS (Eclipse Temurin)** with **Spring Boot `4.2.1`** (Spring MVC via `spring-boot-starter-webmvc`, Spring Framework `7.1`, Jakarta EE `11`) and **Maven Wrapper**.
- **Alternatives Considered:** Java 17 (older LTS, no virtual threads), Java 25 (installed locally at `25.0.1`, newer edge), Spring WebFlux (conflicts with blocking JPA/JDBC semantics), Gradle (unneeded DSL complexity).
- **Rationale:** Java 21 offers production GA virtual threads, `record`s, and broad ecosystem stability; Spring Boot `4.2.1` is the latest stable release with modularized starters and verified Springdoc `3.3.0` compatibility.
- **Positive Consequences:** Clean imperative transactions, broad documentation, fast solo velocity, reproducible Maven Wrapper builds.
- **Negative Consequences:** Requires installing Temurin JDK 21 locally and setting `JAVA_HOME`; Spring Boot 4 modular starter renames (`webmvc`, `flyway`, `security-oauth2-resource-server`) must be followed carefully.
- **Related Requirements:** `NFR-001`–`NFR-011`, `NFR-033`, `NFR-041`.
- **Validation Strategy:** Confirm `java -version` = `21.x` and clean `./mvnw verify` execution in Phase 05+.

---

## ADR-008: Spring Data JPA and JDBC

- **Status:** Accepted
- **Context:** Routine CRUD benefits from ORM ergonomics, while concurrency-critical SQL (`SKIP LOCKED`, atomic conditional capacity updates, row locks) requires exact SQL control.
- **Decision:** Combine **Spring Data JPA + Hibernate ORM `7.4.x`** with **Spring JDBC (`JdbcTemplate` / `JdbcClient`)** sharing the same `DataSource` and `JpaTransactionManager` via **HikariCP**.
- **Alternatives Considered:** JPA only (awkward locking/`SKIP LOCKED`), JDBC only (excessive CRUD boilerplate), MyBatis (extra mapper layer).
- **Rationale:** Leverages the strengths of both while enforcing explicit flush/clear discipline (or isolating high-contention SQL in narrow transactions) to avoid stale Hibernate persistence-context reads.
- **Positive Consequences:** Fast development speed for standard domain flows and razor-sharp SQL guarantees on contested paths.
- **Negative Consequences:** Dual persistence idioms require discipline to avoid mixing stale ORM entities with native JDBC mutations in the same transaction.
- **Related Requirements:** `FR-012`, `FR-058`–`FR-060`, `FR-066`, `NFR-020`–`NFR-026`.
- **Validation Strategy:** Integration tests verifying shared-transaction rollback and absence of stale entity state after JDBC updates.

---

## ADR-009: JWT and Role-Based Authorization

- **Status:** Accepted
- **Context:** Protected endpoints require stateless authentication across `CUSTOMER`, `RESTAURANT`, `RIDER`, and `ADMIN` roles plus strict object-level ownership checks (`BOLA` prevention).
- **Decision:** Use **Spring Security `7.2.0`** with **`spring-boot-starter-security-oauth2-resource-server`** (`JwtEncoder`/`JwtDecoder`), `@PreAuthorize` RBAC, service-level ownership verification, and environment-gated `/api/eval/actors` bootstrapping.
- **Alternatives Considered:** Stateful server sessions (less portable for evaluator API calls), external IdP/OIDC provider (out-of-scope setup/cost).
- **Rationale:** Native Spring Security support aligns with evaluator-compatible JWT generation without building unnecessary registration, password reset, or refresh-token infrastructure.
- **Positive Consequences:** Stateless, standard Bearer JWT security, strong BOLA protection, secrets externalized.
- **Negative Consequences:** Token revocation requires short TTLs (or denylist if ever needed); signing keys must be protected carefully outside source control.
- **Related Requirements:** `FR-001`–`FR-008`, `FR-069`, `FR-078`, `FR-087`–`FR-088`, `NFR-027`, `NFR-028`, `NFR-030`–`NFR-032`.
- **Validation Strategy:** MockMvc + `spring-boot-starter-security-test` matrix covering `401`/`403`, cross-user BOLA (`AC-13`), and disabled `/api/eval/actors` (`AC-15`).

---

## ADR-010: Flyway Database Migrations

- **Status:** Accepted
- **Context:** PostgreSQL partial unique indexes, `CHECK` constraints, and dispatch queue schemas must be versioned deterministically across dev, Testcontainers, and live deployment.
- **Decision:** Use **Flyway `12.11.x`** via explicit **`spring-boot-starter-flyway`** + **`org.flywaydb:flyway-database-postgresql`**, with Hibernate locked to `ddl-auto=validate`.
- **Alternatives Considered:** Liquibase (extra XML/YAML abstraction), Hibernate `ddl-auto=update` (unsafe in prod, lacks partial index/`CHECK` precision).
- **Rationale:** Plain versioned `.sql` migrations provide total control over PostgreSQL features and fail fast if ORM mappings drift from schema.
- **Positive Consequences:** Repeatable migrations, clear code-reviewable SQL diffs, strict startup schema validation.
- **Negative Consequences:** Forward-only discipline requires careful migration numbering; omitting `spring-boot-starter-flyway` in Spring Boot 4 silently skips migrations.
- **Related Requirements:** `NFR-020`–`NFR-026`, `NFR-033`.
- **Validation Strategy:** Boot application against empty Testcontainers PostgreSQL 17 and verify `flyway_schema_history` + Hibernate `validate` pass.

---

## ADR-011: Haversine-Based ETA Estimation

- **Status:** Accepted
- **Context:** Active deliveries need dynamic ETA updates without introducing paid external routing API latency, keys, or rate limits.
- **Decision:** Compute heuristic ETA in-process using the **Haversine formula** ($R = 6{,}371\text{ km}$) with configurable average speed (`25 km/h`), road distance multiplier (`1.3×`), and pickup buffer (`2 min`) pre-pickup (`rider → restaurant + buffer + restaurant → customer`; `rider → customer` post-pickup).
- **Alternatives Considered:** OSRM (extra map hosting/RAM), Google Maps Routes / Mapbox APIs (paid quotas, network latency), ML ETA (requires historical training dataset).
- **Rationale:** Microsecond latency, zero cost, deterministic unit testability, and easy future substitution behind an interface.
- **Positive Consequences:** Predictable performance at `20–2,000` location updates/sec; zero external routing dependency failures.
- **Negative Consequences:** Approximates straight-line distance scaled by `1.3×`; ignores live traffic, weather, and one-way street geometry.
- **Related Requirements:** `FR-072`–`FR-074`, `AS-09`.
- **Validation Strategy:** Unit tests for known pairs (`5 km → 15.6 min` travel, `17.6 min` w/ pickup), zero distance, and pre- vs. post-pickup transitions.

---

## ADR-012: AI Support Through Authorized Function Calling

- **Status:** Provisional *(provider/model configurable via environment variable)*
- **Context:** `M7` requires AI customer support grounded in real order data (`BR-17`) with zero cross-customer leaks (`BR-16`) and graceful failure handling (`NFR-015`).
- **Decision:** Integrate the **Gemini API** via the official Java SDK (`com.google.genai:google-genai:2.12.0`) behind an `AiProvider` adapter port, exposing strictly read-only, JWT-authenticated, ownership-verified tools (`getOrderStatus`, `getDeliveryDetails`, `getEstimatedArrival`, `getDispatchHistory`, `getDelayReason`) plus `DelayClassifier`, `GroundingValidator`, and deterministic fallback.
- **Alternatives Considered:** Spring AI (extra framework weight), Direct OpenAI (paid billing baseline), Local LLM (exceeds `4 GB` RAM host), Rule-based only (weaker natural language UX).
- **Rationale:** Google AI Studio offers free-tier model access (e.g., `Gemini 4 Hydrogen`, `3.8 Flash`, `Flash-Lite`) with native function calling while the adapter interface preserves easy swapping if quotas/terms change.
- **Positive Consequences:** Grounded factual responses, zero unrestricted DB access, prompt-injection defense, outage resilience.
- **Negative Consequences:** Free-tier inputs may be used by Google to improve models (avoid unnecessary PII/secrets); external API latency requires strict timeouts outside DB transactions.
- **Related Requirements:** `FR-077`–`FR-086`, `NFR-015`, `NFR-028`, `NFR-032`.
- **Validation Strategy:** Mocked `AiProvider` tests covering ownership enforcement (`AC-13`), grounding checks, prompt injection, and provider outage deterministic fallback (`AC-10`).

---

## ADR-013: Docker-Based Deployment

- **Status:** Accepted *(specific hosting provider remains provisional)*
- **Context:** Require reproducible local dependencies (`postgres:17.12`, `redis:7.4.12-alpine`) and a live public deployment meeting competition endpoints and `100 HTTP RPS` / `300` SSE stream targets.
- **Decision:** Standardize on **Docker + Docker Compose** for local service orchestration and containerized deployment packaging, with GitHub Actions CI. Keep final hosting **provisional** between **Railway** (`15 min` hard HTTP/SSE cap → requires client reconnect) and a **DigitalOcean-class Docker VPS** (`$24/mo` flat, full reverse-proxy SSE control) pending budget approval.
- **Alternatives Considered:** Bare-metal manual installs (drift risk), Kubernetes (severe overkill for 1 app instance), paid multi-service AWS ECS/RDS setups (cost/complexity).
- **Rationale:** Consistent parity between local dev, Testcontainers CI, and live deployment with minimal operational overhead.
- **Positive Consequences:** Reproducible builds, pinned image tags, clean environment-variable configuration.
- **Negative Consequences:** Local Docker Desktop daemon must be running to pull images and run IT suites; Railway hard `15 min` SSE limit must be accommodated via auto-reconnect.
- **Related Requirements:** `NFR-041`, `NFR-042`.
- **Validation Strategy:** Verify image pulls and `hello-world`, build multi-stage app image in later phase, and run live `20 min` SSE reconnection/streaming verification on chosen host.

---

## ADR-014: Testcontainers-Based Integration Testing

- **Status:** Accepted
- **Context:** Concurrency guarantees (`FOR UPDATE SKIP LOCKED`, partial unique indexes, `CHECK` constraints, `READ COMMITTED` lock ordering) and Redis `GEO` queries cannot be faithfully validated using H2 or mocks.
- **Decision:** Use **Testcontainers `2.0.5`** (`testcontainers-junit-jupiter`, `testcontainers-postgresql`, and `com.redis:testcontainers-redis` / `GenericContainer`) integrated via Spring Boot `@ServiceConnection` alongside **Awaitility `4.3.0`**, **`ExecutorService`**, and **`CountDownLatch`**.
- **Alternatives Considered:** H2 in-memory DB (incompatible SQL/locking semantics), shared persistent dev DB (flaky state leakage), mocks only (zero real DB concurrency verification).
- **Rationale:** Real ephemeral PostgreSQL `17.12` and Redis `7.4.12-alpine` containers verify exact production SQL, Flyway migrations, and race conditions deterministically.
- **Positive Consequences:** High confidence in all 7 zero-violation invariants; reproducible CI execution.
- **Negative Consequences:** Slower test suite startup than pure unit tests (mitigated via Maven Surefire vs. Failsafe separation); requires Docker daemon running.
- **Related Requirements:** `FR-096`, `NFR-020`–`NFR-026`, `NFR-039`, `AC-01`–`AC-16`.
- **Validation Strategy:** Execute full `mvnw verify` suite against Dockerized PostgreSQL 17 and Redis 7.4 once implementation begins (Phase 06–08).

---

## ADR-015: Trigger-Based Rider Capacity Accounting

- **Status:** Accepted *(Phase 07 — supersedes earlier Phase 06 proposal of explicit Java `UPDATE riders SET active_orders = ...` statements)*
- **Context:** In Phase 06, `AssignmentService` / `RiderRepository` proposed issuing explicit `tryAllocateCapacity()` and `releaseCapacity()` SQL updates from Java. The Phase 07 relational schema introduces the PostgreSQL `AFTER INSERT OR UPDATE OR DELETE` trigger `assignment_load` (`maintain_rider_load()` in `V5__assignments.sql`). Having both Java and PostgreSQL mutate `riders.active_orders` would double-count or drift capacity.
- **Decision:** Establish the **PostgreSQL `assignment_load` trigger** as the **single authoritative owner** of `riders.active_orders`.
  - `INSERT` into `delivery_assignments` atomically increments `active_orders` (`WHERE enabled AND active_orders < capacity`), raising `SQLSTATE P7001` (`RIDER_CAPACITY_UNAVAILABLE`) on overflow/disabled rider.
  - `UPDATE` closing an active row (`OLD.ended_at IS NULL → NEW.ended_at IS NOT NULL`) atomically decrements `active_orders` (`WHERE active_orders > 0`), raising `SQLSTATE P7002` on consistency error and `P7004` on invalid/repeated mutations.
  - `DELETE` is rejected (`SQLSTATE P7003`) to preserve history.
  - Java services **must never** write `active_orders`, must map it read-only in JPA (`insertable = false, updatable = false`), and must roll back the entire TX on `P7001` before handling retries in a fresh transaction.
- **Alternatives Considered:**
  1. *Explicit Java-side conditional `UPDATE` only:* Works if every code path obeys convention, but bypassable by future features, admin SQL fixes, or missed calls.
  2. *Both Java and trigger updating `active_orders`:* Forbidden — causes double increment/decrement bugs.
  3. *Dynamic `COUNT(*)` without counter column:* Eliminates denormalized column, but requires scanning active assignments and locking differently under hot concurrency.
- **Rationale:** Guarantees unbypassable capacity integrity at the database boundary regardless of caller language or service path, keeping `0 ≤ active_orders ≤ capacity` mathematically tied to row insertions/closures in `delivery_assignments`.
- **Positive Consequences:** Eliminates dual-ownership drift; impossible to insert an active assignment without consuming a slot or close one without releasing a slot once; atomic rollback on failed statements.
- **Negative Consequences:** Trigger logic lives in SQL (must be versioned via Flyway and tested on real PostgreSQL 17); Hibernate cached `Rider` entities become stale after assignment insert/close unless refreshed/cleared; runtime DB role should restrict direct `UPDATE (active_orders)` in deployment.
- **Related Requirements:** `BR-08`, `BR-15`, `FR-058`–`FR-060`, `FR-066`, `NFR-021`, `NFR-026`, `AC-06`, `AC-12`.
- **Validation Strategy:** `checks/smoke.sql` (single-session constraints & trigger guards) plus multi-connection PostgreSQL 17 Concurrency Tests B, C, and D (`Testcontainers` in Phase 08+).

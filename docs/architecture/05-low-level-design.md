# Low-Level Design — Tomato Live

> **Document Status:** Phase 06 draft (local working tree; proposed implementation blueprint). No Java source files, Flyway SQL migrations, Docker containers, or Spring Boot project code exist yet.
>
> **Diagram Export Status:** All eleven editable Draw.io source files (`diagrams/lld/01–11-*.drawio`) have been created and structurally validated (well-formed XML, unique IDs, valid references, landscape bounds, zero overlaps). Automated SVG rendering/export is **blocked** in this CLI environment (no headless Draw.io CLI, Inkscape, or ImageMagick installed). Relative `.svg` image links below resolve after manual export via VS Code Draw.io Integration (`hediet.vscode-drawio`). Visual rendering inspection remains **pending** post-export.

## 1. Introduction

This Low-Level Design (LLD) translates the accepted Phase 01–05 specifications for **Tomato Live** into a concrete, implementation-ready Java blueprint without generating production source code or SQL migrations.

- **Architecture Baseline:** Modular monolith (`ADR-001`), Java 21 LTS (`ADR-007`), Spring Boot `4.2.1` (Spring MVC, Spring Security `7.2.0`, Hibernate `7.4.x`, Jakarta EE `11`), PostgreSQL `17` (`ADR-002`), Redis `7.4` (`ADR-003`), PostgreSQL-backed durable dispatch queue (`ADR-004`), database-enforced concurrency (`ADR-005`), Server-Sent Events (`ADR-006`), Spring Data JPA + Spring JDBC (`ADR-008`), JWT/RBAC (`ADR-009`), Flyway `12.11.0` (`ADR-010`), Haversine ETA (`ADR-011`), grounded AI support via `com.google.genai:google-genai:2.12.0` (`ADR-012`, *Provisional*), Docker (`ADR-013`), and Testcontainers `2.0.5` (`ADR-014`).
- **Base Package:** `tech.omslabs.tomatolive` (matching planned Spring Initializr metadata from Phase 04).
- **Authoritative State Boundary:** PostgreSQL owns orders, payments, payment events, status history, offers, assignments, rider capacity, idempotency records, and dispatch jobs. Redis owns ephemeral latest rider coordinates (`riders:geo`) and freshness timestamps (`riders:last_seen`).
- **Design Alignment & Discrepancy Resolutions:**
  1. **Module count alignment (Phase 04 vs. Phase 06):** The 14 top-level modules from Phase 04 are preserved. `offer`, `assignment`, and queue-access logic reside cleanly inside `dispatch/` rather than creating extra top-level microservices or fragmenting transactional ownership.
  2. **Original competition brief absent from repository:** External HTTP paths, webhook signature header formats, monetary units, duplicate webhook HTTP acknowledgement codes, and DB-queue eligibility for `M4` remain marked *Needs Brief Verification* / *Provisional* until reconciled against the official brief.
  3. **Optional reassignment vs. `AS-08`:** `AssignmentEndReason.REASSIGNED` is reserved for future/optional admin flows only and does **not** imply automatic reassignment when a rider goes offline.
  4. **Simulator order count note:** Phase 02 (`FR-097`, `NFR-040`) references `300` simulator orders while Phase 03 noted `200` in the brief reference table; keep simulator counts configurable (`application.yml`).

All designs below represent **proposed contracts** pending Phase 07 (Database Schema) and implementation/benchmark validation.

---

## 2. Package Structure

### 2.1 Packaging Approach Comparison

| Criterion | Package by Layer | Package by Feature *(Selected)* |
|---|---|---|
| Navigation during development | Scattered across `controller/`, `service/`, `repository/` | Co-located by business capability |
| Modular monolith boundary enforcement | Weak; encourages cross-layer coupling | Clear ownership per module (`ADR-001`) |
| Refactoring or extracting a module later | Requires moving files across every package | Self-contained directory move |
| Solo developer velocity | More scrolling and merge friction | Faster focused changes inside one package |
| Internal technical clarity | Good for tiny CRUD apps | Preserved via internal subpackages |

**Selection:** **Package by feature with internal technical layers.** Top-level packages correspond to the 14 accepted Phase 04 modules. Internal subpackages (`controller/`, `service/`, `repository/`, `entity/`, `dto/`, `enums/`, `strategy/`, `worker/`, `provider/`, `tools/`) are created **only where needed** — no empty placeholder packages.

### 2.2 Proposed Java Package Hierarchy (Conceptual — Not Created)

```text
src/main/java/tech/omslabs/tomatolive/
├── TomatoLiveApplication.java
├── config/
│   ├── SecurityConfig.java
│   ├── RedisConfig.java
│   ├── AsyncExecutorConfig.java
│   ├── OpenApiConfig.java
│   └── ClockConfig.java
├── common/
│   ├── dto/ApiError.java
│   ├── exception/
│   │   ├── GlobalExceptionHandler.java
│   │   ├── AppException.java
│   │   ├── ConflictException.java
│   │   ├── ForbiddenException.java
│   │   └── ResourceNotFoundException.java
│   ├── filter/RequestCorrelationFilter.java
│   ├── event/
│   │   ├── OrderCreatedEvent.java
│   │   ├── PaymentSucceededEvent.java
│   │   ├── OrderStatusChangedEvent.java
│   │   ├── RiderAssignedEvent.java
│   │   ├── RiderLocationUpdatedEvent.java
│   │   ├── OrderDeliveredEvent.java
│   │   └── OrderCancelledEvent.java
│   └── util/CoordinateValidator.java
├── auth/
│   ├── controller/AuthController.java
│   ├── service/AuthService.java
│   ├── service/JwtTokenService.java
│   ├── service/CustomAuthenticationEntryPoint.java
│   ├── service/CustomAccessDeniedHandler.java
│   ├── repository/UserRepository.java
│   ├── entity/User.java
│   ├── enums/Role.java
│   └── dto/{LoginRequest,TokenResponse,AuthenticatedPrincipal}.java
├── customer/
│   ├── entity/Customer.java
│   └── repository/CustomerRepository.java
├── restaurant/
│   ├── controller/RestaurantController.java
│   ├── entity/Restaurant.java
│   └── repository/RestaurantRepository.java
├── order/
│   ├── controller/OrderController.java
│   ├── service/{OrderService,IdempotencyService,OrderTransitionPolicy}.java
│   ├── repository/{OrderRepository,IdempotencyRepository}.java
│   ├── entity/{Order,OrderItem,IdempotencyRecord,OrderStatusHistory}.java
│   ├── enums/OrderStatus.java
│   └── dto/{CreateOrderRequest,OrderItemRequest,OrderStatusUpdateRequest,OrderResponse}.java
├── payment/
│   ├── controller/PaymentWebhookController.java
│   ├── service/{PaymentService,WebhookSignatureVerifier}.java
│   ├── repository/{PaymentRepository,PaymentEventRepository}.java
│   ├── entity/{Payment,PaymentEvent}.java
│   ├── enums/PaymentStatus.java
│   └── dto/PaymentWebhookPayload.java
├── rider/
│   ├── controller/RiderController.java
│   ├── service/RiderCapacityService.java
│   ├── repository/RiderRepository.java
│   └── entity/Rider.java
├── location/
│   ├── controller/LocationController.java
│   ├── service/LocationService.java
│   ├── store/{RiderLocationStore,RedisRiderLocationStore}.java
│   └── dto/{LocationUpdateRequest,RiderLocation,NearbyRider}.java
├── dispatch/
│   ├── controller/OfferController.java
│   ├── service/{DispatchService,OfferService,AssignmentService,JobQueueService}.java
│   ├── strategy/{RiderSelectionStrategy,NearestRiderStrategy}.java
│   ├── worker/{DispatchWorker,OfferExpirationWorker,JobRecoveryScheduler}.java
│   ├── repository/{DeliveryOfferRepository,DeliveryAssignmentRepository,DispatchJobRepository}.java
│   ├── entity/{DeliveryOffer,DeliveryAssignment,DispatchJob}.java
│   ├── enums/{OfferStatus,DispatchJobStatus,AssignmentEndReason}.java
│   └── dto/{DispatchContext,OfferResponse,OfferAcceptResponse,AssignmentResponse}.java
├── tracking/
│   ├── controller/TrackingController.java
│   ├── service/{TrackingService,SseConnectionRegistry}.java
│   ├── strategy/{EtaCalculator,HaversineEtaCalculator}.java
│   └── dto/{DeliveryContext,TrackingSnapshotResponse,TrackingEventPayload}.java
├── support/
│   ├── controller/SupportController.java
│   ├── service/{SupportService,DelayClassifier,GroundingValidator}.java
│   ├── provider/{AiProvider,GeminiAdapter}.java
│   ├── tools/OrderSupportTools.java
│   ├── enums/DelayReason.java
│   └── dto/{SupportAskRequest,SupportResponse,SupportConversation,AiTurn,ToolResult}.java
├── evaluation/
│   ├── controller/EvaluationController.java
│   └── service/EvaluationService.java
│   └── dto/{EvalActorsRequest,EvalActorsResponse}.java
└── admin/
    ├── controller/AdminController.java
    └── service/AdminService.java

src/main/resources/
├── application.yml
├── application-local.yml
└── db/migration/           # Provisional Flyway location (deferred to Phase 07 — no SQL files yet)
```

> **Note on supporting types:** `AssignmentEndReason`, `DispatchContext`, `DeliveryContext`, `RiderLocation`, `AiTurn`, `SupportConversation`, `GroundingValidator`, `SseConnectionRegistry`, `WebhookSignatureVerifier`, `OrderTransitionPolicy`, and the seven internal event records are included explicitly to eliminate gaps between the class diagrams, interfaces, and service contracts. Optional future strategies (`BatchingRiderStrategy`, `SurgeAwareRiderStrategy`) are **excluded** from the MVP inventory until selected.

---

## 3. Layered Architecture

```text
HTTP Request
    ↓
Spring Security (JWT validation, RBAC, Correlation Filter)
    ↓
Controller (thin HTTP adapter)
    ↓
Request DTO & Jakarta Validation
    ↓
Service (business rules, ownership checks, @Transactional boundary)
    ↓
Domain Rules / Policies / Strategies / Adapters
    ↓
Repository (Spring Data JPA + Spring JDBC) / RiderLocationStore
    ↓
PostgreSQL 17 / Redis 7.4 / Gemini AI Provider
```

| Layer | Responsibility | What Must NOT Live Here |
|---|---|---|
| Controller | Parse path/query/header/body, trigger validation, delegate once to service, map HTTP status | Business rules, SQL, transactions, lock logic, raw entity return |
| Request DTO | Immutable Java `record` carrying validated client input | Server-controlled fields (`status`, `role`, `activeOrders`, `expiresAt`, `paymentStatus`) |
| Service | Orchestrate business workflow, enforce ownership (BOLA), open short DB transactions, publish post-commit events | HTTP servlet coupling, long-lived external HTTP calls inside DB TX |
| Domain / Policy / Strategy | Pure state transitions (`OrderTransitionPolicy`), invariants, rider selection, ETA math, delay classification | Persistence calls, Spring MVC classes, JSON serialization |
| Repository / Store | Parameterized JPA/JDBC/Redis operations, explicit locking (`FOR UPDATE`, `SKIP LOCKED`), conditional updates | Authorization decisions, HTTP status mapping, multi-step workflow orchestration |
| Response DTO | Stable public representation hiding internal fields and DB column layouts | JPA lazy proxies, password hashes, internal claim tokens, SQL stack traces |
| Exception Handler | Map domain/security/validation/DB exceptions into uniform `ApiError` | Sensitive internals, SQL text, credentials, unrelated user data |
| Configuration | Bean wiring, security filter chain, Redis template, executor pools, OpenAPI, `Clock` | Business state mutations |

### Layering Rules
1. Controllers remain thin and never inject repositories directly.
2. Services coordinate transactions along **business operations**, not per repository call.
3. Domain rules stay independent of transport (`HTTP` / `SSE`) concerns.
4. Repositories encapsulate persistence; native SQL/JDBC is allowed for atomic updates and locking (`ADR-008`).
5. Entities are never returned directly from controllers.
6. All dependencies use constructor injection (no field injection).
7. External providers (Redis GEO, Gemini AI) remain isolated behind adapter interfaces (`RiderLocationStore`, `AiProvider`).
8. Transactions stay short and never wrap external network calls or 30-second offer waits.

---

## 4. Domain Entities

All 13 domain entities below are conceptual JPA-mapped types (`@Entity`, planned string enums, UUID identifiers unless noted). Physical SQL column types, foreign keys, partial unique indexes, and Flyway migrations are **deferred to Phase 07**.

### 4.1 `User` (`auth`)
Authenticated identity across all four roles.

| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `email` | `String` | Non-null, unique, normalized lowercase |
| `passwordHash` | `String` | Non-null, bcrypt/Argon2 hash (never returned in DTOs) |
| `role` | `Role` | Non-null, `CUSTOMER`/`RESTAURANT`/`RIDER`/`ADMIN` |
| `enabled` | `boolean` | Disabled users cannot authenticate |
| `createdAt` | `Instant` | Immutable creation timestamp |
| `updatedAt` | `Instant` | Last modification timestamp |

Relationships: `1 : 0..1` to `Customer`, `Restaurant`, or `Rider` depending on `role`.

### 4.2 `Customer` (`customer`)
| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `userId` | `UUID` | Unique FK → `User.id` |
| `displayName` | `String` | Non-null |
| `phone` | `String` | Optional contact info |
| `createdAt` | `Instant` | Creation timestamp |

Relationships: `1 : 0..*` `Order`; `1 : 0..*` `IdempotencyRecord`.

### 4.3 `Restaurant` (`restaurant`)
| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `userId` | `UUID` | Unique FK → `User.id` |
| `name` | `String` | Non-null |
| `latitude` | `double` | WGS84 `[-90, 90]`; constrained to Redis GEO `[-85.05112878, 85.05112878]` when used for `GEOSEARCH` |
| `longitude` | `double` | WGS84 `[-180, 180]` |
| `enabled` | `boolean` | Operational flag |
| `createdAt` | `Instant` | Creation timestamp |

Relationships: `1 : 0..*` `Order`.

### 4.4 `Rider` (`rider`)
| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `userId` | `UUID` | Unique FK → `User.id` |
| `capacity` | `int` | `capacity >= 1` (example competition value: `2`) |
| `activeOrders` | `int` | **Invariant:** `0 ≤ activeOrders ≤ capacity` — **managed exclusively by PostgreSQL `assignment_load` trigger (`V5`, `ADR-015`). Map read-only in JPA (`insertable = false, updatable = false`); never mutate in Java.** |
| `enabled` | `boolean` | Inactive riders cannot receive/accept offers |
| `createdAt` | `Instant` | Creation timestamp |
| `updatedAt` | `Instant` | Last capacity/status change |

Latest rider coordinates and freshness (`last_seen`) reside in **Redis** (`ADR-003`), not PostgreSQL. Relationships: `1 : 0..*` `DeliveryOffer`; `1 : 0..*` `DeliveryAssignment`.

### 4.5 `Order` (`order`)
Central lifecycle aggregate.

| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `customerId` | `UUID` | Non-null FK → `Customer.id` (`BR-01`) |
| `restaurantId` | `UUID` | Non-null FK → `Restaurant.id` (`BR-02`) |
| `status` | `OrderStatus` | Non-null, starts at `PLACED` (`BR-04`) |
| `totalMinorUnits` | `long` | Proposed internal integer minor currency units (e.g., paise/cents); `>= 0`, checked arithmetic (`Math.addExact` / `Math.multiplyExact`) to prevent overflow. **Needs Brief Verification** for external JSON currency contract (`decimal` vs. minor units). |
| `currency` | `String` | ISO 4217 code (e.g., `INR` / `USD` — provisional) |
| `deliveryLatitude` | `double` | Finite WGS84 (Redis GEO bound when computing ETA) |
| `deliveryLongitude` | `double` | Finite WGS84 |
| `placedAt` | `Instant` | Set on creation |
| `acceptedAt` | `Instant` | Nullable; set on `ACCEPTED` |
| `readyAt` | `Instant` | Nullable; set on `READY` |
| `pickedUpAt` | `Instant` | Nullable; set on `PICKED_UP` |
| `deliveredAt` | `Instant` | Nullable; set on `DELIVERED` |
| `cancelledAt` | `Instant` | Nullable; set on `CANCELLED` |
| `updatedAt` | `Instant` | Last lifecycle update |

Relationships: `1 : 1..*` `OrderItem`; `1 : 1` `Payment`; `1 : 0..*` `PaymentEvent`; `1 : 1..*` `OrderStatusHistory`; `1 : 0..*` `DeliveryOffer`; `1 : 0..*` `DeliveryAssignment`; `1 : 0..*` `DispatchJob`; `0..1 : 0..1` `IdempotencyRecord`.

### 4.6 `OrderItem` (`order`)
| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `orderId` | `UUID` | Non-null FK → `Order.id` |
| `itemName` | `String` | Non-null snapshot name |
| `quantity` | `int` | `quantity >= 1` |
| `unitPriceMinorUnits` | `long` | `>= 0`, server-validated (never blind negative values) |
| `lineTotalMinorUnits` | `long` | `Math.multiplyExact(unitPriceMinorUnits, quantity)` |

### 4.7 `Payment` (`payment`)
| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `orderId` | `UUID` | Unique FK → `Order.id` (separate lifecycle from `OrderStatus`) |
| `status` | `PaymentStatus` | Non-null, starts at `PENDING` |
| `expectedAmountMinorUnits` | `long` | Must match `Order.totalMinorUnits` |
| `currency` | `String` | Matches `Order.currency` |
| `providerRef` | `String` | Nullable external payment reference |
| `confirmedAt` | `Instant` | Nullable; set when `SUCCEEDED` |
| `updatedAt` | `Instant` | Last payment state update |

### 4.8 `PaymentEvent` (`payment`)
Immutable provider webhook ledger and deduplication guard (`BR-14`).

| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `orderId` | `UUID` | FK → `Order.id` |
| `paymentId` | `UUID` | FK → `Payment.id` |
| `provider` | `String` | Non-null provider scope (e.g., `mock-pay`) |
| `providerEventId` | `String` | Unique with `provider`: `(provider, providerEventId)` |
| `eventType` | `String` | e.g., `payment.succeeded`, optional `payment.failed` |
| `payloadHash` | `String` | SHA-256 of raw verified body to detect conflicting replay payloads |
| `amountMinorUnits` | `long` | Amount reported by webhook |
| `receivedAt` | `Instant` | Ingestion timestamp |

**Repeated `providerEventId` policy:** Same `payloadHash` → idempotent no-op (no duplicate payment transition or side effect). Different `payloadHash` for the same `providerEventId` → security/integrity conflict logged and rejected (never mutates existing payment state).

### 4.9 `DeliveryOffer` (`dispatch`)
| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `orderId` | `UUID` | Non-null FK → `Order.id` |
| `riderId` | `UUID` | Non-null FK → `Rider.id` |
| `status` | `OfferStatus` | Non-null, starts at `PENDING` (`<= 1` `PENDING` offer per order) |
| `distanceMeters` | `double` | Distance from rider to restaurant at offer time (`>= 0`) |
| `attemptNumber` | `int` | `>= 1`, monotonically increments per order |
| `createdAt` | `Instant` | Set by DB clock |
| `expiresAt` | `Instant` | `createdAt + 30 seconds` (`BR-09`) |
| `acceptedAt` | `Instant` | Nullable; set via `clock_timestamp()` when `ACCEPTED` |

**Validity invariant:** `status == PENDING && clock_timestamp() < expiresAt`. Note: accepting an offer transitions `DeliveryOffer` to `ACCEPTED` and creates a `DeliveryAssignment`, but leaves `Order.status` as `READY` until pickup.

### 4.10 `DeliveryAssignment` (`dispatch`)
| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `orderId` | `UUID` | Non-null FK → `Order.id` |
| `riderId` | `UUID` | Non-null FK → `Rider.id` |
| `offerId` | `UUID` | Unique FK → `DeliveryOffer.id` |
| `assignedAt` | `Instant` | Confirmation timestamp |
| `endedAt` | `Instant` | Nullable — **active when `endedAt == null`** |
| `endReason` | `AssignmentEndReason` | Nullable; required when `endedAt != null` |

**Uniqueness invariant:** Historical rows allowed (`1 : 0..*`), but **at most one active row** (`endedAt == null`) per `orderId` (enforced via PostgreSQL partial unique index in Phase 07, `BR-07`).

### 4.11 `DispatchJob` (`dispatch`)
Durable PostgreSQL-backed asynchronous queue entry (`ADR-004`).

| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `orderId` | `UUID` | Non-null FK → `Order.id` |
| `status` | `DispatchJobStatus` | Non-null, starts at `PENDING` |
| `attemptCount` | `int` | `>= 0`; incremented on claim/retry |
| `availableAt` | `Instant` | Earliest timestamp job may be claimed |
| `claimedAt` | `Instant` | Nullable; set when `PROCESSING` |
| `claimExpiresAt` | `Instant` | Nullable; lease expiry enabling crash recovery |
| `claimToken` | `UUID` | Unique per claim; proves current worker ownership |
| `lastError` | `String` | Nullable truncated failure summary (no secrets/SQL dumps) |
| `createdAt` | `Instant` | Enqueue timestamp |
| `updatedAt` | `Instant` | Last state transition |

### 4.12 `IdempotencyRecord` (`order`)
Customer-scoped request deduplication (`BR-13`).

| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `customerId` | `UUID` | Non-null FK → `Customer.id` |
| `idempotencyKey` | `String` | Non-null; business unique key: **`(customerId, idempotencyKey)`** |
| `requestHash` | `String` | SHA-256 fingerprint of canonicalized request body |
| `orderId` | `UUID` | Nullable until order inserted in same TX; unique when set |
| `responseBody` | `String` | JSON snapshot of original response (`JSONB` planned in Phase 07) |
| `responseStatus` | `Integer` | HTTP status of original response (e.g., `201`) |
| `createdAt` | `Instant` | Creation timestamp |

**Claim-before-order rollback safety:** Inside `TX-1`, `INSERT ... ON CONFLICT (customer_id, idempotency_key) DO NOTHING` claims the key **before** creating `Order`, `OrderItem`, and `Payment`. If any subsequent insert fails, PostgreSQL rolls back the entire transaction — including the claimed key row — preventing permanently poisoned/unusable keys. If `ON CONFLICT` detects an existing row, `OrderService` reads it: same `requestHash` → replay stored `responseBody`/`responseStatus`; different `requestHash` → throw `IDEMPOTENCY_CONFLICT` (`409`).

### 4.13 `OrderStatusHistory` (`order`)
Append-only audit trail for order state changes and AI delay evidence.

| Attribute | Java Type | Constraints / Notes |
|---|---|---|
| `id` | `UUID` | Primary key |
| `orderId` | `UUID` | Non-null FK → `Order.id` |
| `fromStatus` | `OrderStatus` | Nullable for initial `null → PLACED` |
| `toStatus` | `OrderStatus` | Non-null target state |
| `actorUserId` | `UUID` | Authenticated user or system actor ID |
| `actorRole` | `Role` | Role performing the transition |
| `reason` | `String` | Optional short reason (e.g., cancellation reason) |
| `changedAt` | `Instant` | Transition timestamp |

---

## 5. Enumerations

All seven enumerations use JPA string persistence (`@Enumerated(EnumType.STRING)`) to avoid brittle ordinal reordering.

| Enum | Values | Terminal States | Mandatory vs. Optional |
|---|---|---|---|
| `Role` | `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN` | N/A | All 4 **Mandatory** (`M1`, `ADR-009`) |
| `OrderStatus` | `PLACED`, `ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED` | `DELIVERED`, `CANCELLED` | Core lifecycle mandatory; `CANCELLED` rules are **proposed policy** pending brief confirmation |
| `PaymentStatus` | `PENDING`, `SUCCEEDED`, `FAILED` | `SUCCEEDED` | `PENDING`, `SUCCEEDED` mandatory (`M6`); **`FAILED` optional/provider-dependent** |
| `OfferStatus` | `PENDING`, `ACCEPTED`, `EXPIRED`, `REJECTED`, `CANCELLED` | `ACCEPTED`, `EXPIRED`, `REJECTED`, `CANCELLED` | `PENDING`/`ACCEPTED`/`EXPIRED` mandatory; explicit rider decline (`REJECTED`) optional; capacity-driven reject & `CANCELLED` derived |
| `DispatchJobStatus` | `PENDING`, `PROCESSING`, `COMPLETED`, `FAILED`, `CANCELLED` | `COMPLETED`, `FAILED`, `CANCELLED` | Derived from `ADR-004` durable queue design |
| `AssignmentEndReason` | `DELIVERED`, `CANCELLED`, `REASSIGNED` | N/A (reason tag) | `DELIVERED`, `CANCELLED` required; **`REASSIGNED` optional/future only** (does not imply auto-reassignment on offline rider) |
| `DelayReason` | `PAYMENT_PENDING`, `RESTAURANT_PREPARATION`, `NO_AVAILABLE_RIDER`, `RIDER_ACCEPTANCE_TIMEOUT`, `RIDER_OFFLINE`, `DELIVERY_DELAY`, `UNKNOWN` | N/A (classification) | Derived for grounded AI delay explanation (`M7`, `UC-24`) |

---

## 6. UML Class Diagram

### 6.1 Domain Class Diagram

![Domain Class Diagram](../../diagrams/lld/01-domain-class-diagram.svg)

*Source:* [01-domain-class-diagram.drawio](../../diagrams/lld/01-domain-class-diagram.drawio) (`2560 × 1440`, 13 three-compartment UML entities centered around `Order`, 0 overlaps, 0 bad references). *Pending manual SVG export via VS Code Draw.io Integration.*

#### Verified Relationships (17 Total)

| # | Relationship | Historical Multiplicity | Active / Concurrency Note |
|---|---|---|---|
| 1 | `User` — `Customer` | `1 : 0..1` | Present when `role == CUSTOMER` |
| 2 | `User` — `Restaurant` | `1 : 0..1` | Present when `role == RESTAURANT` |
| 3 | `User` — `Rider` | `1 : 0..1` | Present when `role == RIDER` |
| 4 | `Customer` — `Order` | `1 : 0..*` | Ownership anchor (`BR-01`, `BR-16`) |
| 5 | `Restaurant` — `Order` | `1 : 0..*` | Ownership anchor (`BR-02`) |
| 6 | `Customer` — `IdempotencyRecord` | `1 : 0..*` | Unique `(customerId, idempotencyKey)` (`BR-13`) |
| 7 | `IdempotencyRecord` — `Order` | `0..1 : 0..1` | Linked atomically inside creation TX |
| 8 | `Order` *— `OrderItem` | `1 : 1..*` | Composition (deleted/archived with order) |
| 9 | `Order` *— `Payment` | `1 : 1` | Created together at `PLACED` |
| 10 | `Order` *— `PaymentEvent` | `1 : 0..*` | Unique `(provider, providerEventId)` (`BR-14`) |
| 11 | `Order` *— `OrderStatusHistory` | `1 : 1..*` | Append-only lifecycle log |
| 12 | `Order` *— `DispatchJob` | `1 : 0..*` | Initial enqueue + retry/redispatch jobs |
| 13 | `Order` *— `DeliveryOffer` | `1 : 0..*` | **≤ 1 `PENDING` offer per order** (partial unique index) |
| 14 | `Order` *— `DeliveryAssignment` | `1 : 0..*` | **≤ 1 active (`endedAt == null`) assignment per order** (`BR-07`) |
| 15 | `Rider` — `DeliveryOffer` | `1 : 0..*` | Historical offers sent to rider |
| 16 | `Rider` — `DeliveryAssignment` | `1 : 0..*` | Bounded concurrently by `0 ≤ activeOrders ≤ capacity` (`BR-08`) |
| 17 | `DeliveryOffer` — `DeliveryAssignment` | `1 : 0..1` | Only an `ACCEPTED` offer spawns an assignment |

**UML Constraint Notes on Diagram:**
- At most one active assignment per order (`endedAt == null`).
- At most one `PENDING` offer per order.
- `0 ≤ activeOrders ≤ capacity` for every rider.
- Database relationships are modeled as UML associations/compositions — **not** Java inheritance.

### 6.2 Service, Strategy & Adapter Class Diagram

![Service Class Diagram](../../diagrams/lld/02-service-class-diagram.svg)

*Source:* [02-service-class-diagram.drawio](../../diagrams/lld/02-service-class-diagram.drawio) (`2300 × 1320`, 0 overlaps, 0 bad references). *Pending manual SVG export via VS Code Draw.io Integration.*

---

## 7. Interfaces

Only true variation points and external boundaries receive interfaces (avoiding one-to-one interfaces for ordinary services).

### 7.1 `RiderSelectionStrategy` (`dispatch.strategy`)
```java
public interface RiderSelectionStrategy {

    Optional<NearbyRider> selectRider(
        DispatchContext context,
        List<NearbyRider> candidates
    );
}
```
- **Initial implementation:** `NearestRiderStrategy` (picks lowest `distanceMeters`, deterministic tie-break on `riderId`).
- **Future optional implementations (not in MVP):** `BatchingRiderStrategy` (`B1`), `SurgeAwareRiderStrategy` (`B2`).
- **Inputs/Outputs:** Pre-filtered eligible candidate list → `Optional<NearbyRider>`. Empty list returns `Optional.empty()` (triggers delayed retry, never throws).
- **Failure behavior:** Pure in-memory computation; null/empty candidates guarded safely.

### 7.2 `EtaCalculator` (`tracking.strategy`)
```java
public interface EtaCalculator {

    Duration calculateEta(
        DeliveryContext context
    );
}
```
- **Initial implementation:** `HaversineEtaCalculator` (`ADR-011`, uses configurable average city speed and pickup/dropoff legs).
- **Failure behavior:** Returns zero/minimum clamped `Duration` if already at destination; rejects non-finite coordinates via `CoordinateValidator`.
- **Constraint:** Must remain fast and side-effect-free for 5-second fan-out updates.

### 7.3 `RiderLocationStore` (`location.store`)
```java
public interface RiderLocationStore {

    void updateLocation(
        UUID riderId,
        double latitude,
        double longitude,
        Instant updatedAt
    );

    Optional<RiderLocation> getLocation(
        UUID riderId
    );

    List<NearbyRider> findNearby(
        double latitude,
        double longitude,
        double radiusKm
    );
}
```
- **Initial implementation:** `RedisRiderLocationStore` (`riders:geo` + `riders:last_seen`, `ADR-003`).
- **Critical constraints:** Redis GEO expects **(longitude, latitude)** order and Mercator latitude **`[-85.05112878, 85.05112878]`**. Caller must validate finite coordinates before calling.
- **Failure behavior:** Propagates transient store failure exception (`ServiceUnavailableException`) so dispatch workers schedule delayed retry without losing the job and HTTP ingestion reports `503` cleanly.

### 7.4 `AiProvider` (`support.provider`)
```java
public interface AiProvider {

    AiTurn generate(
        SupportConversation conversation
    );
}
```
- **Initial implementation:** `GeminiAdapter` (`com.google.genai:google-genai:2.12.0`, `ADR-012` — *Provisional*).
- **Failure behavior:** Enforces configured connect/read timeout; maps HTTP `429`/`5xx`/timeouts to typed provider exception so `SupportService` falls back deterministically to verified PostgreSQL evidence.
- **Constraint:** Never receives DB credentials, unrestricted SQL tools, or authorization control.

---

## 8. Service Contracts

All DTO parameter types and endpoint shapes remain **provisional** until API contract design and reconciliation with the official competition brief.

### 8.1 `OrderService` (`order.service`) — `FR-009`–`FR-025`, `ADR-002`, `ADR-004`
- **Dependencies:** `OrderRepository`, `IdempotencyService`, `OrderTransitionPolicy`, `JobQueueService`, `PaymentRepository`, `AssignmentService`, `OfferService`, `ApplicationEventPublisher`.

| Method Signature | Auth | TX | Preconditions / Postconditions / Side Effects |
|---|---|---|---|
| `OrderResponse createOrder(UUID customerId, String idempotencyKey, CreateOrderRequest req)` | `CUSTOMER` (self) | `REQUIRED` (`TX-1`) | Validates non-empty key & items; claims `(customerId, key)` first; replays identical hash or throws `409 IDEMPOTENCY_CONFLICT`; inserts `PLACED` order, items, `PENDING` payment, history, response snapshot. Publishes `OrderCreatedEvent` after commit. |
| `OrderResponse getOrder(UUID orderId, AuthenticatedPrincipal p)` | Owner `CUSTOMER` / `RESTAURANT` / assigned `RIDER` / `ADMIN` | `readOnly = true` | BOLA check → `403` if unrelated, `404` if missing. |
| `OrderResponse updateStatus(UUID orderId, OrderStatus target, AuthenticatedPrincipal p)` | Role-specific | `REQUIRED` | Internal/delegation helper validating `OrderTransitionPolicy`. |
| `OrderResponse acceptOrder(UUID orderId, UUID restaurantId)` | `RESTAURANT` (owner) | `REQUIRED` | Locks `Order`; asserts `PLACED` & `Payment.status == SUCCEEDED` (else `409 PAYMENT_REQUIRED_FOR_ACCEPTANCE`); writes history; publishes `OrderStatusChangedEvent` after commit. |
| `OrderResponse markReady(UUID orderId, UUID restaurantId)` | `RESTAURANT` (owner) | `REQUIRED` | Locks `Order`; asserts `ACCEPTED → READY`; writes history + inserts `DispatchJob(PENDING)` **in same TX**; publishes `OrderStatusChangedEvent` after commit. |
| `OrderResponse markPickedUp(UUID orderId, UUID riderId)` | Assigned `RIDER` | `REQUIRED` | Locks `Order`; verifies active assignment belongs to `riderId` & `READY → PICKED_UP`; writes history; publishes `OrderStatusChangedEvent`. |
| `OrderResponse markDelivered(UUID orderId, UUID riderId)` | Assigned `RIDER` | `REQUIRED` | Locks `Order` & active assignment; asserts `PICKED_UP → DELIVERED` (idempotent no-op if already delivered by same rider); conditionally closes assignment (`WHERE ended_at IS NULL`, `DELIVERED`) so the `V5` trigger releases `active_orders` **once** (`ADR-015`); writes history; publishes `OrderDeliveredEvent` after commit. |
| `OrderResponse cancelOrder(UUID orderId, AuthenticatedPrincipal p, String reason)` | Policy-based (`CUSTOMER` at `PLACED`, `RESTAURANT`/`ADMIN` pre-pickup) | `REQUIRED` | Locks `Order` → pending `Offer` → `Rider` → active `Assignment`; rejects `PICKED_UP`/`DELIVERED` (`409`); cancels pending offers, cancels pending jobs, conditionally closes active assignment (`CANCELLED`) so the `V5` trigger releases capacity once; writes history; publishes `OrderCancelledEvent` after commit. *(Proposed cancellation policy; refund handling unresolved.)* |

### 8.2 `PaymentService` (`payment.service`) — `FR-026`–`FR-037`, `BR-03`, `BR-14`
- **Dependencies:** `WebhookSignatureVerifier`, `PaymentRepository`, `PaymentEventRepository`, `OrderRepository`, `ApplicationEventPublisher`.

| Method Signature | Auth | TX | Notes |
|---|---|---|---|
| `void processWebhook(byte[] rawBody, String signature, String timestamp)` | HMAC-SHA256 on raw bytes | Calls verifier *before* TX, then `REQUIRED` (`TX-2`) | Rejects invalid/stale signature (`401`) without parsing JSON; claims unique `(provider, providerEventId)`; duplicate same-hash → idempotent no-op (`TBC: 200`); late event on `CANCELLED` order cannot reopen order. |
| `void validateAmount(Order order, long amountMinorUnits, String currency)` | Internal | Same TX | Rejects mismatch (`409`/`400`) and rolls back confirmation. |
| `boolean recordPaymentEvent(PaymentEvent event)` | Internal | Same TX | Uses `ON CONFLICT DO NOTHING` (`returns true` only if newly inserted). |
| `void confirmPayment(Order order, Payment payment, PaymentEvent event)` | Internal | Same TX | Transitions `Payment` → `SUCCEEDED`; publishes `PaymentSucceededEvent` after commit. |
| `boolean isPaymentSuccessful(UUID orderId)` | Internal | `REQUIRED`/`SUPPORTS` | Read helper checking `PaymentStatus.SUCCEEDED`. |

### 8.3 `LocationService` (`location.service`) — `FR-038`–`FR-046`, `ADR-003`
- **Dependencies:** `RiderLocationStore`, `CoordinateValidator`, `ApplicationEventPublisher`.
- **No DB transaction** on the 5-second hot path.

| Method Signature | Auth | Notes |
|---|---|---|
| `void updateLocation(UUID riderId, LocationUpdateRequest req)` | `RIDER` (self) | Validates finite coords within Redis GEO bounds; calls `locationStore.updateLocation(...)`; publishes `RiderLocationUpdatedEvent` **directly after successful Redis write** (not `@TransactionalEventListener(AFTER_COMMIT)`). |
| `Optional<RiderLocation> getCurrentLocation(UUID riderId)` | Internal / `ADMIN` | Reads Redis coordinates + `last_seen`. |
| `boolean isOnline(UUID riderId, Instant now)` | Internal | True iff `last_seen` exists and `now - last_seen < 60s` (`BR-10`). |
| `List<NearbyRider> findNearbyRiders(double lat, double lon, double radiusKm, Instant now)` | Internal | Queries Redis `GEOSEARCH`, excludes stale riders (`>= 60s`), preserves distance order. |
| `int removeStaleLocations(Duration maxAge)` | Scheduled / Internal | Optional hygiene sweep removing long-dead rider keys from `riders:geo` & `riders:last_seen`. |

### 8.4 `DispatchService` (`dispatch.service`) — `FR-047`–`FR-067`, `ADR-004`, `ADR-005`
- **Dependencies:** `JobQueueService`, `OrderRepository`, `RiderRepository`, `DeliveryOfferRepository`, `DeliveryAssignmentRepository`, `LocationService`, `RiderSelectionStrategy`.

| Method Signature | TX | Notes |
|---|---|---|
| `void processJob(DispatchJob job, UUID claimToken)` | **No TX around Redis call**; opens narrow `TX-2b` for persistence | Checks order eligibility, queries `findNearbyRiders()`, filters PG capacity/eligibility, calls `selectRider()`, revalidates `claimToken` & order state in `TX-2b`, inserts offer (`+30s`), marks job `COMPLETED`. |
| `List<NearbyRider> findEligibleRiders(DispatchContext ctx)` | Read-only PG filter | Excludes disabled riders, `activeOrders >= capacity`, offline riders, and riders already offered for same attempt window if policy dictates. |
| `Optional<NearbyRider> selectRider(DispatchContext ctx, List<NearbyRider> c)` | None | Delegates to `RiderSelectionStrategy`. |
| `DeliveryOffer createOffer(Order order, NearbyRider rider, int attempt, UUID claimToken)` | Inside `TX-2b` | Guarded by `claimToken` + partial unique index (`≤ 1` `PENDING` offer per order). |
| `void scheduleRetry(UUID jobId, UUID claimToken, Instant availableAt, String err)` | `REQUIRED` | Conditional update guarded by `claimToken` (`PROCESSING → PENDING`); marks `FAILED` if max attempts exceeded. |
| `void reconcileOrder(UUID orderId)` | `REQUIRED` | Recovery helper checking `READY` orders with neither active assignment, pending offer, nor pending/processing job. |

### 8.5 `OfferService` (`dispatch.service`) — `FR-053`–`FR-062`, `ADR-005`
- **Dependencies:** `OrderRepository`, `DeliveryOfferRepository`, `RiderRepository`, `AssignmentService`, `JobQueueService`.

| Method Signature | Auth | TX | Notes |
|---|---|---|---|
| `List<OfferResponse> getPendingOffers(UUID riderId)` | `RIDER` (self) | `readOnly = true` | Returns rider's unexpired `PENDING` offers (`clock_timestamp() < expiresAt`). |
| `OfferAcceptResponse acceptOffer(UUID offerId, UUID riderId)` | `RIDER` (offer owner) | `REQUIRED` (`TX-1`) | Locks `Order → Offer → Rider`; checks ownership, `READY`, `PENDING`, **`clock_timestamp() < expiresAt`**; delegates to `AssignmentService.assignRider()`; marks `ACCEPTED`. If expired/full, rolls back `TX-1` and lets caller/separate `TX-2` persist `EXPIRED`/`REJECTED` + retry enqueue. |
| `int expireOffer(UUID offerId)` / `expireDueOffers(int batch)` | Worker | `REQUIRED` | Conditionally transitions `PENDING → EXPIRED` where `expiresAt <= clock_timestamp()` and durably enqueues retry `DispatchJob` in the same TX. |
| `int cancelOffers(UUID orderId)` | Internal | Same TX (`cancelOrder`) | Bulk transitions `PENDING → CANCELLED` for cancelled order. |

### 8.6 `AssignmentService` (`dispatch.service`) — `FR-057`–`FR-062`, `BR-07`, `BR-08`, `BR-15`
- **Dependencies:** `DeliveryAssignmentRepository`, `RiderRepository`, `RiderCapacityService`, `ApplicationEventPublisher`.

| Method Signature | TX | Notes |
|---|---|---|
| `DeliveryAssignment assignRider(Order order, DeliveryOffer offer, Rider rider)` | `MANDATORY` (joins `acceptOffer` TX) | Asserts no active assignment, inserts `DeliveryAssignment(endedAt = null)` — **`V5` `assignment_load` trigger atomically allocates 1 slot or raises `SQLSTATE P7001` (`ADR-015`)**; registers `AFTER_COMMIT` `RiderAssignedEvent`. |
| `Optional<DeliveryAssignment> getActiveAssignment(UUID orderId)` | `SUPPORTS` | Reads active row (`endedAt == null`). |
| `boolean completeAssignment(UUID orderId, UUID riderId)` | `MANDATORY` | Conditional close (`WHERE order_id = :id AND ended_at IS NULL`, `endReason = DELIVERED`) → **trigger releases capacity once** iff `rowsUpdated == 1`! |
| `boolean cancelAssignment(UUID orderId)` | `MANDATORY` | Conditional close (`WHERE ended_at IS NULL`, `endReason = CANCELLED`) → trigger releases capacity once iff a row was closed. |

### 8.7 `TrackingService` (`tracking.service`) — `FR-068`–`FR-076`, `ADR-006`, `ADR-011`
- **Dependencies:** `OrderRepository`, `AssignmentService`, `LocationService`, `EtaCalculator`, `SseConnectionRegistry`.

| Method Signature | Auth | Notes |
|---|---|---|
| `SseEmitter subscribe(UUID orderId, UUID customerId)` | Owner `CUSTOMER` (`ADMIN` optional per ACM) | Short read-only auth check → registers emitter **before** snapshot (subscribe-then-snapshot) → emits `snapshot` → holds **zero DB TX** while stream is open. |
| `TrackingSnapshotResponse getSnapshot(UUID orderId)` | Internal | Builds authoritative snapshot from PG order/assignment + Redis coords (if assigned) + ETA. |
| `void publishLocation(RiderLocationUpdatedEvent e)` | Internal | Finds rider's active assignments, computes ETA, pushes `rider_location` + `eta_updated` only to authorized emitters. |
| `void publishOrderStatus(OrderStatusChangedEvent e)` | Internal | Pushes `order_status` event to active subscribers for `orderId`. |
| `void publishAssignment(RiderAssignedEvent e)` | Internal | Pushes `rider_assigned` with initial ETA if rider location exists. |
| `void closeSubscription(UUID orderId, String terminalEvent, Object payload)` | Internal | Sends `delivered` or `cancelled`, completes emitters, removes from `SseConnectionRegistry`. |

### 8.8 `SupportService` (`support.service`) — `FR-077`–`FR-086`, `ADR-012` (*Provisional*)
- **Dependencies:** `OrderRepository`, `AiProvider`, `OrderSupportTools`, `DelayClassifier`, `GroundingValidator`.

| Method Signature | Auth | Notes |
|---|---|---|
| `SupportResponse ask(UUID customerId, SupportAskRequest req)` | Owner `CUSTOMER` | Checks ownership in PG **before** calling AI (`403` otherwise); runs bounded tool-calling loop (`maxToolCalls`, e.g., `3`) with timeout outside any DB TX; validates draft via `GroundingValidator`. |
| `Order authorizeOrderAccess(UUID orderId, UUID customerId)` | Internal | Queries `WHERE id=:orderId AND customer_id=:customerId`. |
| `ToolResult executeTool(String toolName, UUID orderId, UUID customerId, Map<String, Object> args)` | Internal | Strict allowlist (`getOrderDetails`, `getDispatchStatus`, `getDeliveryTimeline`); ignores model-supplied IDs in favor of server-bound `orderId`. |
| `DelayReason classifyDelay(EvidenceBundle evidence)` | Internal | Deterministic rule mapping in `DelayClassifier`. |
| `boolean validateResponse(String draft, EvidenceBundle evidence)` | Internal | Verifies factual fields (status, times, ETA, order ID) against evidence. |
| `SupportResponse buildFallbackResponse(EvidenceBundle evidence, DelayReason reason)` | Internal | Deterministic template answer used on timeout, provider failure, missing evidence, or grounding failure. |

### 8.9 `EvaluationService` (`evaluation.service`) — `FR-087`–`FR-091`
- Guarded by environment flag (`EVAL_ENABLED=false` in production; aligned with Phase 08 API contract and ACM Section 2).
- Methods: `createActors(EvalActorsRequest)`, `createCustomers(int)`, `createRestaurants(int)`, `createRiders(int, int)`, `generateCoordinates(GeoBounds, int)`, `generateTokens(List<User>)`. Creates deterministic seeded actors inside an admin/eval-gated TX without bypassing production auth rules.

### 8.10 Supporting Services
- **`AuthService` (`auth.service`):** Authenticates credentials, hashes passwords, issues signed JWTs (`JwtTokenService`), wires `CustomAuthenticationEntryPoint` (`401`) and `CustomAccessDeniedHandler` (`403`).
- **`IdempotencyService` (`order.service`):** Computes canonical SHA-256 request fingerprint, claims key via `IdempotencyRepository`, distinguishes equivalent replay vs. `IDEMPOTENCY_CONFLICT`.
- **`RiderCapacityService` (`rider.service`):** Read-only capacity availability checks and consistency verification helpers. *(Phase 07 / `ADR-015` update: does **not** increment or decrement `active_orders`; PostgreSQL `assignment_load` trigger is the sole mutator.)*
- **`OrderTransitionPolicy` (`order.service`):** Pure immutable transition table mapping `(OrderStatus, Role)` → allowed target statuses.
- **`JobQueueService` (`dispatch.service`):** Wraps `enqueue()`, `claimAvailableJobs(limit)`, `completeJob(id, token)`, `rescheduleJob(...)`, `failJob(...)`, `cancelPendingForOrder(orderId)`, `recoverExpiredClaims()`.
- **`AdminService` (`admin.service`):** Read-only operational views (`Monitor Orders`, `Rider Availability`, `Delay Classifications`) and authorized cancellation delegation (`ADMIN`).

---

## 9. Data Transfer Objects

All DTOs are proposed immutable Java `record` types. Exact field names remain provisional pending API contract design.

> **Phase 08 API Contract Alignment:** External REST routes, `snake_case` JSON properties (`request_id`, `order_id`, `offer_id`, `rider_id`, `payment_status`, `delay_reason`, `lat`/`lng`, `total`, `unit_price`), and exact webhook/SSE contracts are locked in [docs/api/01-api-contract.md](../api/01-api-contract.md) and [tomato-openapi.yaml](../api/tomato-openapi.yaml). Where earlier Phase 06 sequence labels showed illustrative routes (e.g., `/ready`, `/offers/{id}/accept`, `/riders/me/location`), the evaluator-compatible routes are `POST /api/orders/{id}/status`, `POST /api/riders/{id}/offers/{offerId}/accept`, and `POST /api/riders/{id}/location`. Java `record` fields remain `camelCase` and serialize as `snake_case`.

| DTO Group | Key Fields & Proposed Java Types | Required / Optional | Validation & Security Rules |
|---|---|---|---|
| Order Creation (`CreateOrderRequest`) | `restaurantId: UUID`, `items: List<OrderItemRequest>`, `deliveryLat: double`, `deliveryLon: double` | All required (`Idempotency-Key` header required) | `@NotNull`, `@NotEmpty` items (`quantity >= 1`), finite coords; **no** `total`, `status`, `customerId`, or `paymentStatus` accepted from client |
| Order Status Update (`OrderStatusUpdateRequest`) | `reason: String` | Optional (`cancel` only) | Max length (e.g., 250 chars); target state derived from endpoint, never arbitrary client enum |
| Order Retrieval (`OrderResponse`) | `id: UUID`, `customerId: UUID`, `restaurantId: UUID`, `status: OrderStatus`, `paymentStatus: PaymentStatus`, `totalMinorUnits: long`, `currency: String`, `items: List<...>`, lifecycle `Instant`s, `assignedRiderId: UUID` (nullable) | Response | Never exposes `passwordHash`, `claimToken`, or unrelated user PII |
| Location Update (`LocationUpdateRequest`) | `latitude: double`, `longitude: double`, `recordedAt: Instant` (optional) | `lat`, `lon` required | Reject `NaN`/`Infinity`; WGS84 `[-90,90]`/`[-180,180]` **and** Redis GEO Mercator **`lat ∈ [-85.05112878, 85.05112878]`**; `riderId` derived from JWT |
| Delivery Offer Retrieval (`OfferResponse`) | `offerId: UUID`, `orderId: UUID`, `status: OfferStatus`, `distanceMeters: double`, `expiresAt: Instant`, pickup/dropoff coords | Response | Returned only to owning `RIDER` |
| Delivery Offer Acceptance (`OfferAcceptResponse`) | `offerId: UUID`, `assignmentId: UUID`, `orderId: UUID`, `orderStatus: OrderStatus`, `assignedAt: Instant` | Response | Empty body accepted; `riderId` strictly from JWT; `orderStatus` stays `READY` |
| Payment Webhook (`PaymentWebhookPayload`) | `eventId: String`, `orderId: UUID`, `eventType: String`, `amountMinorUnits: long`, `currency: String`, `providerRef: String` | Required after HMAC | **Parsed strictly AFTER HMAC-SHA256 verification against raw `byte[]` request body** + timestamp replay check |
| Customer Support (`SupportAskRequest` / `SupportResponse`) | Req: `orderId: UUID`, `question: String` (bounded length); Res: `answer: String`, `delayReason: DelayReason`, `grounded: boolean`, `aiUsed: boolean`, `evidenceSummary: Map<String,Object>` | All req fields required | Ownership validated in PG before AI call |
| Evaluation Actor Creation (`EvalActorsRequest` / `Response`) | `customers: int`, `restaurants: int`, `riders: int`, `riderCapacity: int`, `bounds` | Required positive bounds | Disabled unless env flag enabled; caps max batch size |
| Live Tracking (`TrackingSnapshotResponse` / `TrackingEventPayload`) | `eventType: String`, `orderId: UUID`, `orderStatus: OrderStatus`, `riderLocation: RiderLocation` (nullable), `etaSeconds: Long` (nullable), `riderOnline: Boolean`, `occurredAt: Instant`, `seq: long` | Response / SSE `data` | Customer sees rider coords only when order has active assignment |
| Error Response (`ApiError`) | `timestamp: Instant`, `status: int`, `code: String`, `message: String`, `path: String`, `requestId: String` | Response | Standardized record (see Section 16) |

### Mass-Assignment Defense
Client request bodies are explicitly forbidden from setting or mutating:
- Rider `capacity` or `activeOrders` (unless dedicated admin endpoint explicitly authorizes capacity configuration).
- Active `DeliveryAssignment` links.
- Server-controlled `OrderStatus`.
- `PaymentStatus` or verification timestamps.
- User `Role` or `enabled` flags.
- `DeliveryOffer.expiresAt` or `DispatchJob.claimToken`.

---

## 10. Repository Contracts

12 persistence contracts encapsulate all PostgreSQL and Redis access:

| Contract | Key Specialized Operations | Concurrency / Safety Mechanism |
|---|---|---|
| `UserRepository` | `findByEmailIgnoreCase(String)` | Unique email lookup |
| `CustomerRepository` | `findByUserId(UUID)` | Ownership resolution |
| `RestaurantRepository` | `findByUserId(UUID)` | Ownership resolution |
| `RiderRepository` | `findByIdForUpdate(UUID)`, `findByUserId(UUID)` *(read-only `active_orders` mapping)* | **No Java capacity mutation methods (`ADR-015`).** `V5` `assignment_load` trigger atomically increments/decrements `riders.active_orders` on `delivery_assignments` `INSERT`/`UPDATE` (`P7001`/`P7002`). Refresh stale JPA `Rider` entities after assignment writes. |
| `OrderRepository` | `Optional<Order> findByIdForUpdate(UUID orderId)`, `findByIdAndCustomerId(UUID, UUID)` | `PESSIMISTIC_WRITE` row lock (`SELECT ... FOR UPDATE`) |
| `IdempotencyRepository` | `int tryClaim(UUID customerId, String key, String hash)`, `findByCustomerIdAndIdempotencyKey(...)`, `completeClaim(...)` | `INSERT ... ON CONFLICT DO NOTHING` inside creation TX |
| `PaymentRepository` | `Optional<Payment> findByOrderIdForUpdate(UUID orderId)` | Row lock during webhook confirmation |
| `PaymentEventRepository` | `int tryInsertEvent(PaymentEvent)`, `findByProviderAndProviderEventId(...)` | Unique `(provider, provider_event_id)` deduplication |
| `DeliveryOfferRepository` | `Optional<DeliveryOffer> findByIdForUpdate(UUID offerId)`, `findPendingByRiderId(...)`, `expireDueOffers(...)`, `cancelPendingByOrderId(UUID)` | Row lock + `clock_timestamp()` conditional updates + partial unique index |
| `DeliveryAssignmentRepository` | `Optional<DeliveryAssignment> findActiveByOrderId(UUID orderId)`, `findActiveByRiderId(UUID)`, `int closeActiveAssignment(UUID orderId, AssignmentEndReason, Instant)` | `WHERE ended_at IS NULL` partial unique index; `closeActiveAssignment` returns `1` only once |
| `DispatchJobRepository` | `List<DispatchJob> claimAvailableJobs(int limit, UUID token, Instant leaseUntil)`, `int completeIfClaimed(...)`, `int rescheduleIfClaimed(...)`, `int cancelPendingByOrderId(UUID)`, `int recoverExpiredClaims(Instant now)` | `FOR UPDATE SKIP LOCKED` + `WHERE id = :id AND claim_token = :token` ownership guard |
| `RiderLocationStore` | `updateLocation(...)`, `getLocation(...)`, `findNearby(...)` | Redis GEO + `riders:last_seen` (Section 7.3) |

**JPA + JDBC Shared Transaction Rule (`ADR-008`):** Spring JDBC (`JdbcTemplate` / `JdbcClient`) and Spring Data JPA share the same `DataSourceTransactionManager`/`JpaTransactionManager` connection inside `@Transactional` methods. Whenever native SQL or JDBC updates a row that is already managed in the Hibernate persistence context, the service **must** either execute `entityManager.flush()` before JDBC and `entityManager.clear()` afterward, or keep JDBC conditional updates in a narrow dedicated transaction / avoid re-reading stale cached entities in the same session.

---

## 11. Design Patterns

| Pattern | Application in Tomato Live | Why Selected |
|---|---|---|
| **Strategy** | `RiderSelectionStrategy` (`NearestRiderStrategy`) | Swaps selection algorithm (`B1`/`B2` later) without rewriting dispatch |
| **Strategy** | `EtaCalculator` (`HaversineEtaCalculator`) | Replaces Haversine with road-routing API later cleanly |
| **Repository** | 11 PG repositories + `RiderLocationStore` | Isolates SQL/JPA/Redis locking from business orchestration |
| **Adapter** | `AiProvider` (`GeminiAdapter`), `RiderLocationStore` (`RedisRiderLocationStore`) | Decouples domain from vendor SDKs and wire formats |
| **Observer** | Spring internal events → `TrackingService` | Keeps order/location services decoupled from SSE emitter registry |
| **Dependency Injection** | Constructor injection across all beans | Testable with fakes/mocks and Testcontainers |
| **Transition Table** | `OrderTransitionPolicy` | Single auditable source of legal `(from, role, to)` transitions |
| **DTO** | Immutable Java `record` request/response types | Prevents entity leakage and mass assignment |
| **Producer–Consumer** | `OrderService` → `dispatch_jobs` → `DispatchWorker` | Durable asynchronous decoupling (`ADR-004`) |
| **Factory** *(Optional)* | `EvaluationService` actor creation helpers | Generates consistent seeded customers/restaurants/riders |

*See UML diagram:* [02-service-class-diagram.svg](../../diagrams/lld/02-service-class-diagram.svg) (`02-service-class-diagram.drawio`).

---

## 12. State Machines

All four state machine diagrams use formal UML notation (`INITIAL`, rounded states, labeled `trigger [guard] / side effect`, `FINAL` bullseyes). Pending manual SVG export via VS Code Draw.io Integration.

### 12.1 Order State Machine
![Order State Machine](../../diagrams/lld/03-order-state-machine.svg)

*Source:* [03-order-state-machine.drawio](../../diagrams/lld/03-order-state-machine.drawio) (`1920 × 1080`).

| Current State | Allowed Next States | Trigger | Authorized Actor | Guard Condition & Key Side Effect |
|---|---|---|---|---|
| *(Initial)* | `PLACED` | `createOrder` | `CUSTOMER` | Valid DTO + claimed idempotency key; creates `PENDING` payment |
| `PLACED` | `ACCEPTED` | `acceptOrder` | Owner `RESTAURANT` | `Payment.status == SUCCEEDED` (`BR-03`) |
| `PLACED` | `CANCELLED` | `cancelOrder` *(Proposed)* | Owner `CUSTOMER` / `RESTAURANT` / `ADMIN` | Cancel pending jobs; refund handling unresolved |
| `ACCEPTED` | `READY` | `markReady` | Owner `RESTAURANT` | Atomically enqueues `DispatchJob(PENDING)` in same TX |
| `ACCEPTED` | `CANCELLED` | `cancelOrder` *(Proposed)* | Owner `RESTAURANT` / `ADMIN` | Cancel pending jobs |
| `READY` | `PICKED_UP` | `markPickedUp` | Assigned `RIDER` | Active assignment owned by rider (**offer acceptance alone never transitions to `PICKED_UP`!**) |
| `READY` | `CANCELLED` | `cancelOrder` *(Proposed)* | Owner `RESTAURANT` / `ADMIN` | Invalidate pending offers, cancel jobs, close assignment & release capacity once |
| `PICKED_UP` | `DELIVERED` | `markDelivered` | Assigned `RIDER` | Close assignment (`DELIVERED`), release capacity once (`BR-15`), close SSE |
| `DELIVERED` | *(None — terminal)* | — | — | Repeated delivery completion is idempotent no-op |
| `CANCELLED` | *(None — terminal)* | — | — | Blocks further dispatch, acceptance, or late payment reopening |

**Illegal transitions (always rejected with `409 INVALID_ORDER_TRANSITION` or `PAYMENT_REQUIRED_FOR_ACCEPTANCE`):** `PLACED → READY`, `PLACED → PICKED_UP`, `PLACED → DELIVERED`, `ACCEPTED → PICKED_UP`, `ACCEPTED → DELIVERED`, `READY → DELIVERED`, `PICKED_UP → CANCELLED`, `DELIVERED → *`, `CANCELLED → *`, and any backward transition.

### 12.2 Payment State Machine
![Payment State Machine](../../diagrams/lld/04-payment-state-machine.svg)

*Source:* [04-payment-state-machine.drawio](../../diagrams/lld/04-payment-state-machine.drawio) (`1920 × 1080`).

- **Mandatory lifecycle:** `INITIAL → PENDING → SUCCEEDED → FINAL`.
- **Optional provider-dependent transitions:** `PENDING → FAILED`, `FAILED → SUCCEEDED` (retry while order remains `PLACED` and not `CANCELLED`).
- **Invariants:** Raw-body HMAC-SHA256 + timestamp verified before parsing; exact amount/currency match; duplicate `providerEventId` causes no duplicate effect; invalid signatures leave state unchanged; late payment confirmation **cannot reopen a `CANCELLED` order**. Refunds/chargebacks are out of scope (unresolved business policy).

### 12.3 Delivery Offer State Machine
![Delivery Offer State Machine](../../diagrams/lld/05-offer-state-machine.svg)

*Source:* [05-offer-state-machine.drawio](../../diagrams/lld/05-offer-state-machine.drawio) (`1920 × 1080`).

| Transition | Condition / Policy |
|---|---|
| `INITIAL → PENDING` | Created by `DispatchWorker` (`expiresAt = createdAt + 30s`) |
| `PENDING → ACCEPTED` | Valid acceptance before `expiresAt` (`clock_timestamp() < expiresAt`), order `READY`, capacity allocated |
| `PENDING → EXPIRED` | Deadline reached (`clock_timestamp() >= expiresAt`); durably enqueues retry job |
| `PENDING → REJECTED` | Capacity/eligibility unavailable (explicit rider decline optional) |
| `PENDING → CANCELLED` | Order transitioned to `CANCELLED` |

All four target states are **terminal** for that offer. A late acceptance attempt is a **rejected operation** (`409 OFFER_EXPIRED`), not a new state transition. Repeated successful acceptance by the same rider does not allocate capacity again. A subsequent rider always receives a **new** offer row with a new ID and 30-second TTL.

### 12.4 Dispatch Job State Machine
![Dispatch Job State Machine](../../diagrams/lld/06-dispatch-job-state-machine.svg)

*Source:* [06-dispatch-job-state-machine.drawio](../../diagrams/lld/06-dispatch-job-state-machine.drawio) (`1920 × 1080`).

- `INITIAL → PENDING` (enqueued atomically in `markReady` TX or retry enqueue).
- `PENDING → PROCESSING` (`claimAvailableJobs` with `FOR UPDATE SKIP LOCKED`, assigns fresh `claimToken` & `claimExpiresAt`).
- **`PROCESSING → PENDING` (two distinct causes):**
  1. *Delayed Retry:* No eligible riders or transient Redis error (`availableAt = now + backoff`, guarded by `claimToken`).
  2. *Expired Worker Claim (Crash Recovery):* `claimExpiresAt < clock_timestamp()` — recovery clears stale token and returns job to `PENDING` for reclaim with a **new** `claimToken`.
- `PROCESSING → COMPLETED` (offer persisted; guarded by `claimToken`). **Semantics:** `COMPLETED` means this dispatch attempt finished — *not* that the order is assigned or delivered.
- `PROCESSING → FAILED` (max retries / unrecoverable error; records `lastError`).
- `PROCESSING → CANCELLED` / `PENDING → CANCELLED` (order cancelled or already assigned).

---

## 13. Sequence Diagrams

All five UML sequence diagrams progress top-to-bottom with explicit activation bars, `alt`/`loop`/`opt` frames, transaction boundary boxes, and zero label/shape overlaps. Pending manual SVG export via VS Code Draw.io Integration.

### 13.1 Order Creation and Payment Webhook Sequence
![Order and Payment Sequence](../../diagrams/lld/07-order-payment-sequence.svg)

*Source:* [07-order-payment-sequence.drawio](../../diagrams/lld/07-order-payment-sequence.drawio) (`2560 × 1780`). Covers Steps `1–14` (claim-before-order `TX-1`, same-hash replay, conflicting-hash `409`, rollback clearing key) and Steps `W1–W9` (raw-body HMAC check before JSON parse, `TX-2` event dedup, amount/cancelled validation, idempotent ack note). *Refs: `FR-009`–`FR-037`, `AC-01`, `AC-02`, `AC-09`, `ADR-002`.*

### 13.2 Asynchronous Dispatch Sequence
![Dispatch Sequence](../../diagrams/lld/08-dispatch-sequence.svg)

*Source:* [08-dispatch-sequence.drawio](../../diagrams/lld/08-dispatch-sequence.drawio) (`2560 × 1740`). Separates HTTP `READY` + enqueue (`TX-1`) from independent worker processing via a prominent **`Asynchronous Processing Boundary`**, using short `TX-2a` (claim), Redis lookup *outside* any DB TX, and `TX-2b` (`claimToken`-guarded offer insert + job completion). Covers all six recovery/retry `alt` paths. Worker **never** sleeps 30 seconds. *Refs: `FR-047`–`FR-067`, `AC-03`, `AC-04`, `AC-11`, `ADR-003`, `ADR-004`.*

### 13.3 Atomic Offer Acceptance Sequence *(Highest Concurrency Priority)*
![Offer Acceptance Sequence](../../diagrams/lld/09-offer-acceptance-sequence.svg)

*Source:* [09-offer-acceptance-sequence.drawio](../../diagrams/lld/09-offer-acceptance-sequence.drawio) (`2680 × 1940`). Shows Steps `1–17` locking `Order → Offer → Rider`, post-lock **`clock_timestamp() < expiresAt`**, assignment insert firing the `V5` `assignment_load` trigger (atomic capacity increment / `P7001` on overflow, `ADR-015`), partial unique index guard, post-commit `RiderAssignedEvent`, all nine failure/rollback outcomes, and the **Separate TX-2 Pattern** for persisting expiry/rejection + retry after `TX-1` rolls back. *Refs: `FR-055`–`FR-062`, `AC-05`, `AC-06`, `AC-12`, `ADR-005`, `ADR-015`.*

### 13.4 Live Tracking and 5-Second Location Ingestion Sequence
![Tracking Sequence](../../diagrams/lld/10-tracking-sequence.svg)

*Source:* [10-tracking-sequence.drawio](../../diagrams/lld/10-tracking-sequence.drawio) (`2560 × 1840`). Implements subscribe-then-snapshot SSE (`GET /api/orders/{id}/track`) holding **zero DB transactions** open, independent 5-second `loop` writing Redis and publishing `RiderLocationUpdatedEvent` directly (not `AFTER_COMMIT`), heartbeats, 60-second `rider_offline`, proxy timeout/reconnect (`Railway` 15-min cap), and terminal `delivered`/`cancelled` cleanup. *Refs: `FR-038`–`FR-046`, `FR-068`–`FR-076`, `AC-07`, `AC-08`, `ADR-003`, `ADR-006`, `ADR-011`.*

### 13.5 Grounded AI Customer Support Sequence
![AI Support Sequence](../../diagrams/lld/11-ai-support-sequence.svg)

*Source:* [11-ai-support-sequence.drawio](../../diagrams/lld/11-ai-support-sequence.drawio) (`2560 × 1740`). Performs mandatory PG ownership check *before* invoking `AI Provider` (no DB TX held during network call), bounded tool loop with strict allowlist & server-bound `orderId`, `DelayClassifier`, `GroundingValidator`, and deterministic fallbacks for BOLA, unsupported tool, timeout, 5xx, missing evidence, and grounding failure. *Refs: `FR-077`–`FR-086`, `AC-10`, `ADR-012`.*

---

## 14. Transaction Boundaries

All database transactions use PostgreSQL **`READ COMMITTED`** combined with explicit row locks, conditional updates, and constraints (`ADR-005`).

| Operation | Entry Service | Records Accessed & Locks | Validation / Commit Condition | Rollback Condition | Post-Commit Event / Retry |
|---|---|---|---|---|---|
| Create order | `OrderService.createOrder` | `idempotency_records`, `orders`, `order_items`, `payments`, `order_status_history` | Unique claim acquired, items/coords valid, total computed without overflow | Any insert/validation failure rolls back **including claimed key** | `OrderCreatedEvent`; safe client retry w/ same key |
| Confirm payment | `PaymentService.processWebhook` | `payment_events`, `orders` (`FOR UPDATE`), `payments` (`FOR UPDATE`) | HMAC already passed; new `providerEventId`, amount matches, order not `CANCELLED` | Amount mismatch or `CANCELLED` order rolls back confirmation | `PaymentSucceededEvent` |
| Accept restaurant order | `OrderService.acceptOrder` | `orders` (`FOR UPDATE`), `payments`, `order_status_history` | Owner matches, `PLACED`, `Payment == SUCCEEDED` | Wrong state / unpaid / unauthorized | `OrderStatusChangedEvent` |
| Mark `READY` | `OrderService.markReady` | `orders` (`FOR UPDATE`), `order_status_history`, `dispatch_jobs` | Owner matches, `ACCEPTED → READY`; enqueue **in same TX** | Transition failure rolls back both status & job | `OrderStatusChangedEvent` |
| Claim dispatch job | `JobQueueService.claimAvailableJobs` | `dispatch_jobs` (`FOR UPDATE SKIP LOCKED`) | `PENDING` & `availableAt <= now`; sets `claimToken` & `claimExpiresAt` | DB error leaves job unclaimed | Returns immediately; **no lock held during Redis** |
| Generate offer | `DispatchService.processJob` (`TX-2b`) | `orders` (`FOR UPDATE`), `delivery_offers`, `dispatch_jobs` | `READY`, no active assignment, `claimToken` still current | Stale token, dup pending offer, cancelled order | Separate TX marks `CANCELLED`/`PENDING` retry if needed |
| Accept offer | `OfferService.acceptOffer` | `orders`, `delivery_offers`, `riders` (`FOR UPDATE` in exact order!), `delivery_assignments` | `READY`, `PENDING`, owner, `clock_timestamp() < expiresAt`; offer `ACCEPTED`, assignment insert triggers `V5` atomic slot allocation (`ADR-015`) | `P7001`, expired check, or `23505` rolls back full TX (zero leaked slot) | `RiderAssignedEvent`; separate `TX-2` for `EXPIRED`/`REJECTED` + retry |
| Expire offer | `OfferService.expireOffer` | `delivery_offers` (`FOR UPDATE`), `dispatch_jobs` | `PENDING` & `expiresAt <= clock_timestamp()` | Already accepted/cancelled → no-op | Enqueues retry job atomically in same TX |
| Cancel order | `OrderService.cancelOrder` | `orders`, `delivery_offers`, `riders`, `delivery_assignments`, `dispatch_jobs`, `order_status_history` | Authorized actor, pre-pickup (`PLACED`/`ACCEPTED`/`READY`); conditional close lets `V5` trigger release capacity once | Already `PICKED_UP`/`DELIVERED` or unauthorized | `OrderCancelledEvent` |
| Complete delivery | `OrderService.markDelivered` | `orders`, `riders`, `delivery_assignments`, `order_status_history` | Assigned rider, `PICKED_UP → DELIVERED`; conditional close (`WHERE ended_at IS NULL`) lets `V5` trigger release capacity once | Wrong rider / wrong state | `OrderDeliveredEvent` |

### Spring & PostgreSQL Transaction Rules
1. **Proxy invocation only:** `@Transactional` methods must be called via Spring-managed bean proxies; self-invocation inside the same class silently skips transaction creation.
2. **Rollback semantics:** Throw unchecked exceptions (or configure explicit `rollbackFor`) for business/validation aborts so Spring never commits half-finished state.
3. **No external I/O inside locks:** Redis GEO lookups, Gemini HTTP calls, and 30-second offer waits **never** execute inside a DB transaction.
4. **JPA + JDBC coherence:** Flush before / clear after native SQL updates when mixing Hibernate entities with JDBC (`ADR-008`).
5. **Caught constraint violations abort PG transactions:** In PostgreSQL, catching `DataIntegrityViolationException` (`23505`) inside an active TX does **not** make that TX usable again (`25P02: current transaction is aborted`). Use `ON CONFLICT DO NOTHING`, conditional `UPDATE`s, `SAVEPOINT`s, or a separate `REQUIRES_NEW` transaction for post-failure state persistence.
6. **After-commit events only:** Publish success events after commit (`AFTER_COMMIT`).

---

## 15. Concurrency Control

Seven core concurrency scenarios govern correctness (`NFR-020`–`NFR-026`, zero permitted violations):

### Scenario 1 — Competing Riders for One Order
Two riders concurrently attempt to accept offers for the same order.
- Both lock `Order` first (`FOR UPDATE`), serializing execution.
- First winner validates no active assignment, allocates capacity, inserts `DeliveryAssignment(endedAt = null)`, commits.
- Second thread re-reads after acquiring lock, sees existing active assignment, rolls back → `409 ORDER_ALREADY_ASSIGNED`.
- **Defense in depth:** Partial unique index on `delivery_assignments(order_id) WHERE ended_at IS NULL` guarantees `Active assignments ≤ 1` even if application code has a bug. An application-level `exists()` check alone is insufficient under `READ COMMITTED`.

### Scenario 2 — One Rider Accepting Multiple Orders
Given `capacity = 2`, `active_orders = 1` (1 remaining slot), two concurrent requests target the same rider.
- Both lock `Order` → `DeliveryOffer` → `Rider`, mark their respective offers `ACCEPTED`, and insert into `delivery_assignments`.
- Inside `V5__assignments.sql` (`ADR-015`), the `assignment_load` `AFTER INSERT` trigger executes:
```sql
UPDATE riders
SET active_orders = active_orders + 1,
    updated_at    = clock_timestamp()
WHERE id = NEW.rider_id
  AND enabled = TRUE
  AND active_orders < capacity;
```
- **Single-owner rule:** Java does **not** issue this `UPDATE` itself. Exactly one insert succeeds (`active_orders = 2`); the second fails with `SQLSTATE P7001` (`RIDER_CAPACITY_UNAVAILABLE`) and rolls back completely (`409 RIDER_CAPACITY_EXCEEDED`). Any later failure in the winning transaction also rolls back the trigger's increment.

### Scenario 3 — Acceptance Arriving Before Expiration, Locking Afterward
Timeline: created `10:00:00`, expires `10:00:30`, HTTP request arrives `10:00:29`, row lock acquired `10:00:31`, expiry worker runs `10:00:35`.
- **Policy outcome:** **Reject acceptance (`409 OFFER_EXPIRED`).**
- **Why `NOW()` fails:** PostgreSQL `NOW()` / `CURRENT_TIMESTAMP` returns **transaction-start time** (`10:00:29`), which would falsely pass `< 10:00:30` after a 2-second lock wait!
- **Required fix:** Check **`clock_timestamp() < expires_at`** *after* acquiring the locks (`Order → Offer → Rider`). Roll back any tentative state, then expire & enqueue retry in a separate `TX-2`.

### Scenario 4 — Cancellation Racing with Acceptance
Both operations lock `Order` first:
- **Cancellation wins first:** Order becomes `CANCELLED`, pending offers become `CANCELLED`, pending jobs become `CANCELLED`. Acceptance acquires lock afterward, observes `CANCELLED`, rolls back (`409 INVALID_ORDER_TRANSITION`).
- **Acceptance wins first:** Assignment is created, order stays `READY`. Cancellation acquires lock afterward, rechecks cancellation policy (`READY` allowed for `RESTAURANT`/`ADMIN`), closes the new assignment (`CANCELLED`), cancels order, and releases capacity **exactly once**.

### Scenario 5 — 100 Concurrent Equivalent Idempotent Order Requests
- All 100 requests hit `INSERT INTO idempotency_records (customer_id, idempotency_key, request_hash) ... ON CONFLICT DO NOTHING`.
- **1** request inserts the row, creates 1 `Order` + 1 `Payment`, stores `responseBody`/`responseStatus`, commits.
- **99** concurrent requests see conflict (waiting on uncommitted unique key lock until winner commits), read committed row: matching `requestHash` → replay original response; differing `requestHash` → `409 IDEMPOTENCY_CONFLICT`.
- Different customers may independently reuse the exact same `Idempotency-Key`. If the winning transaction rolls back, the key lock clears and the key is not left stuck.

### Scenario 6 — Worker Claim Expiration (Stale Worker Protection)
1. Worker A claims job `J1` (`claimToken = T1`, `claimExpiresAt = t+30s`).
2. Worker A stalls (GC pause / slow Redis). Lease expires.
3. Recovery resets `J1` to `PENDING`; Worker B reclaims `J1` (`claimToken = T2`).
4. Worker A wakes up and attempts `TX-2b` with `T1`.
- **Protection:** `TX-2b` validates `WHERE id = :jobId AND claim_token = :T1 AND status = 'PROCESSING'` **inside the same transaction as `INSERT INTO delivery_offers`** (not just the final job update!). `0` rows match → Worker A rolls back completely; Worker B's work proceeds uncorrupted.

### Scenario 7 — Duplicate Concurrent Delivery Completion
Two concurrent `markDelivered` requests hit the same order:
- Both lock `Order` first. Winner transitions `PICKED_UP → DELIVERED`, runs conditional `UPDATE delivery_assignments ... WHERE ended_at IS NULL` (`rowsUpdated = 1`), and the `V5` `assignment_load` trigger decrements `active_orders` **once** (guarded by `active_orders > 0` / `P7002`), committing together.
- Second thread observes `DELIVERED` and the conditional update matches `0` rows (trigger does not fire) → **no second capacity release**, never negative `active_orders`. Direct updates to already-closed assignments raise `P7004`.

### Global Lock Ordering & Deadlock Strategy
Consistent lock acquisition order across overlapping transactions:
1. **`Order`**
2. **`DeliveryOffer`**
3. **`Rider`**
4. **`DeliveryAssignment`**

Extended interactions:
- `Payment` confirmation locks `Order` → `Payment` (unique `payment_events` insert runs via `ON CONFLICT DO NOTHING` first with no cross-row lock).
- `IdempotencyRecord` claim touches only its own `(customer_id, idempotency_key)` row prior to inserting a brand-new `Order`.
- `OrderStatusHistory` is append-only (no lock contention).
- `DispatchJob` claiming (`TX-2a`) runs in its own short TX using `SKIP LOCKED` and never locks `Order`/`Rider` concurrently during claiming.

Because external lock conflicts or PG serialization/deadlock (`40P01`) cannot be ruled out with 100% mathematical certainty across ad-hoc future queries, retryable deadlock/serialization failures receive **bounded exponential retry** (e.g., max 2 retries) at the transaction boundary.

---

## 16. Exception Handling

### 16.1 Standard Error Contract
```java
public record ApiError(
    Instant timestamp,
    int status,
    String code,
    String message,
    String path,
    String requestId   // Serializes externally as JSON "request_id" (Phase 08 contract)
) {}
```

### 16.2 Proposed Error Code Mappings *(Verify Against Official Brief)*

| Error Code | Proposed HTTP Status | Typical Trigger |
|---|---:|---|
| `VALIDATION_ERROR` | `400` | Invalid DTO, negative quantity, non-finite/out-of-range coords |
| `IDEMPOTENCY_KEY_REQUIRED` | `400` | Missing/blank `Idempotency-Key` on `POST /api/orders` |
| `INVALID_TOKEN` | `401` | Missing, expired, or tampered JWT |
| `INVALID_SIGNATURE` | `401` | Failed HMAC-SHA256 or stale webhook timestamp |
| `ACCESS_DENIED` | `403` | Role mismatch or BOLA ownership violation |
| `ORDER_NOT_FOUND` | `404` | Order missing |
| `RIDER_NOT_FOUND` | `404` | Rider missing |
| `OFFER_NOT_FOUND` | `404` | Offer missing |
| `INVALID_ORDER_TRANSITION` | `409` | Illegal lifecycle move or cancelled order acceptance |
| `PAYMENT_REQUIRED_FOR_ACCEPTANCE` | `409` | Restaurant accepts unpaid order |
| `OFFER_EXPIRED` | `409` | Acceptance after 30-second deadline |
| `RIDER_CAPACITY_EXCEEDED` | `409` | Atomic capacity update returned `0` rows |
| `ORDER_ALREADY_ASSIGNED` | `409` | Active assignment already exists |
| `IDEMPOTENCY_CONFLICT` | `409` | Same idempotency key reused with different payload |
| `RATE_LIMIT_EXCEEDED` | `429` | Optional rate limiter tripped (`B3`) |
| `SERVICE_UNAVAILABLE` | `503` | Transient Redis / DB / AI failure |
| `INTERNAL_SERVER_ERROR` | `500` | Unexpected unhandled error |

> **Duplicate payment webhook note:** Harmless retries of an already-processed valid webhook (`same providerEventId`, `same payloadHash`) must **not** automatically return `409 Conflict` — payment providers typically expect idempotent `200 OK` acknowledgement. Reconcile exact expectation against the official brief.

### 16.3 Handling Infrastructure
- `GlobalExceptionHandler` (`@RestControllerAdvice`): maps validation, domain exceptions, `DataIntegrityViolationException` (translated safely — never leaks constraint SQL), and transient dependency errors into `ApiError`.
- `CustomAuthenticationEntryPoint` (`401`) and `CustomAccessDeniedHandler` (`403`): return JSON `ApiError` from Spring Security filters before reaching controllers.
- `RequestCorrelationFilter`: propagates/generates `X-Request-Id` into SLF4J MDC and `ApiError.requestId`.
- **Safe logging:** Never log passwords, JWTs, webhook secrets, API keys, raw authorization headers, full stack traces to clients, or unrelated customer order data.

---

## 17. Internal Events

| Event Record | Payload Fields | Publisher | Consumer | Timing | Durability |
|---|---|---|---|---|---|
| `OrderCreatedEvent` | `orderId`, `customerId`, `restaurantId`, `occurredAt` | `OrderService` | Metrics / Logging | `AFTER_COMMIT` | Non-durable (in-process) |
| `PaymentSucceededEvent` | `orderId`, `paymentId`, `amountMinorUnits`, `occurredAt` | `PaymentService` | Order monitoring / Metrics | `AFTER_COMMIT` | Non-durable (in-process) |
| `OrderStatusChangedEvent` | `orderId`, `fromStatus`, `toStatus`, `occurredAt` | `OrderService` | `TrackingService` | `AFTER_COMMIT` | Non-durable (recovered by snapshot) |
| `RiderAssignedEvent` | `orderId`, `riderId`, `assignmentId`, `assignedAt` | `AssignmentService` | `TrackingService` | `AFTER_COMMIT` | Non-durable (recovered by snapshot) |
| `RiderLocationUpdatedEvent` | `riderId`, `latitude`, `longitude`, `updatedAt` | `LocationService` | `TrackingService` | **Direct publish after Redis OK** | Non-durable (next 5s update supersedes) |
| `OrderDeliveredEvent` | `orderId`, `riderId`, `deliveredAt` | `OrderService` | `TrackingService` | `AFTER_COMMIT` | Non-durable (terminal snapshot fallback) |
| `OrderCancelledEvent` | `orderId`, `cancelledAt`, `reason` | `OrderService` | `TrackingService` | `AFTER_COMMIT` | Non-durable (terminal snapshot fallback) |

### Timing & Durability Rules
- **Transactional events:** Use `@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)` so rolled-back mutations never push phantom tracking notifications.
- **Redis location event caveat:** Updating Redis does **not** start a PostgreSQL transaction. Publishing `RiderLocationUpdatedEvent` via `@TransactionalEventListener(AFTER_COMMIT)` would silently drop every update! `LocationService` invokes `eventPublisher.publishEvent(...)` **directly after Redis confirms success**.
- **Duplicate/overlapping terminal event avoidance:** For `DELIVERED` and `CANCELLED`, emit **only** `OrderDeliveredEvent` / `OrderCancelledEvent` (not a redundant `OrderStatusChangedEvent` simultaneously) so `TrackingService` emits one terminal SSE frame and closes emitters cleanly once.
- **Mechanism comparison:**

| Operation | Mechanism |
|---|---|
| Critical dispatch work | Durable PostgreSQL `dispatch_jobs` queue (`ADR-004`) |
| Business tracking notification | Internal `AFTER_COMMIT` event |
| Location notification | Direct event after successful Redis update |
| Lost tracking update recovery | Authoritative SSE `snapshot` on reconnect |
| Future cross-instance fan-out | Redis Pub/Sub (`ADR-006`) |

---

## 18. Design Constraints

1. **Modular monolith only** (`ADR-001`) — no microservices, Kafka, RabbitMQ, or separate API gateway.
2. **PostgreSQL authoritative** (`ADR-002`, `ADR-005`) — Redis never decides assignment legality or rider capacity.
3. **Timing constants** — 5s location updates, 60s offline cutoff, 30s offer TTL (configurable via `application.yml`).
4. **Redis GEO latitude limit** — Mercator accepts `[-85.05112878, 85.05112878]`; `CoordinateValidator` must enforce bounds and `lon`-before-`lat` ordering.
5. **No unverified claims** — All throughput targets, lock behaviors, and concurrency invariants remain *unimplemented designs* until integration tests (`Testcontainers`, `AC-01`–`AC-16`) and load runs complete.
6. **Hosting SSE constraint** — If deployed on Railway (`15 min` max HTTP request cap), clients must reconnect and hydrate via `snapshot` to support 20-minute tracking windows (`ADR-006`).
7. **Brief verification open items** — External API paths, webhook signature header format, monetary JSON shape, duplicate webhook status code, refund policy, cancellation policy authority, `M4` DB-queue acceptance, and `B1`–`B3`/`E1`–`E3` marks.
8. **Scope boundary** — Phase 06 creates **zero** Java source files, Flyway SQL files, Dockerfiles, or deployed resources.

---

## 19. Technical Walkthrough Preparation

Concise answers grounded strictly in the **proposed** Phase 06 design (not implemented or tested yet):

1. **Why package by feature?** Keeps every business capability (`order`, `dispatch`, `tracking`, `support`) cohesive inside the modular monolith, enforces clear ownership, and avoids scattering single-feature edits across giant global layer packages.
2. **Why separate controllers from services?** Controllers handle HTTP mapping, validation, and status codes; services own authorization, transactions, and domain coordination — keeping business logic reusable by workers and tests without mocking HTTP.
3. **Why separate domain entities from DTOs?** Prevents exposing internal fields (`passwordHash`, `claimToken`), blocks mass-assignment attacks (`status`, `role`, `activeOrders`), and decouples public API evolution from JPA schema changes.
4. **Why use both JPA and JDBC?** JPA handles routine entity CRUD cleanly, while JDBC/native SQL provides exact control over `FOR UPDATE SKIP LOCKED`, conditional atomic capacity updates, `ON CONFLICT DO NOTHING`, and `clock_timestamp()` checks (`ADR-008`).
5. **Why use strategy and adapter interfaces?** Only true variation points (`RiderSelectionStrategy`, `EtaCalculator`) and external boundaries (`RiderLocationStore`, `AiProvider`) get interfaces so future options (`B1`/`B2`, road routing, other LLM vendors) swap in cleanly without over-abstracting ordinary services.
6. **How does the order state machine prevent illegal transitions?** `OrderTransitionPolicy` validates `(currentStatus, actorRole, targetStatus)` under an `Order` row lock (`FOR UPDATE`), backed by audit history and rejection of illegal moves with `409 INVALID_ORDER_TRANSITION`.
7. **Why are payment and order lifecycles separate?** An order starts `PLACED` while payment is `PENDING`; retries, invalid signatures, optional failures, and duplicate webhooks mutate payment independently without corrupting order lifecycle states or reopening cancelled orders.
8. **Why does accepting an offer not change the order to `PICKED_UP`?** Accepting an offer only confirms rider commitment (`DeliveryAssignment` created, offer `ACCEPTED`). Physical pickup occurs later when the rider reaches the restaurant and marks `PICKED_UP`.
9. **How is rider capacity enforced concurrently?** Solely by the PostgreSQL `assignment_load` trigger (`V5__assignments.sql`, `ADR-015`). Inserting into `delivery_assignments` atomically increments `active_orders` only `WHERE enabled AND active_orders < capacity`, raising `P7001` to roll back on overflow — Java never updates `active_orders` directly.
10. **How do we prevent multiple assignments for one order?** Locking `Order` first serializes competing acceptances, checking `ended_at IS NULL` after locking catches earlier winners, and a PostgreSQL partial unique index on `delivery_assignments(order_id) WHERE ended_at IS NULL` backs it up at the database layer.
11. **What happens when acceptance arrives before expiration but locks afterward?** Acceptance rejects with `409 OFFER_EXPIRED` because the final check evaluates `clock_timestamp() < expires_at` *after* lock acquisition rather than using transaction-start `NOW()`. A separate `TX-2` marks the offer `EXPIRED` and enqueues retry.
12. **What happens when cancellation races with acceptance?** Both lock `Order` first. If cancellation wins, acceptance sees `CANCELLED` and rolls back. If acceptance wins, cancellation checks policy, closes the active assignment, cancels the order, and releases capacity exactly once.
13. **How do concurrent duplicate order requests stay idempotent?** `INSERT ... ON CONFLICT (customer_id, idempotency_key) DO NOTHING` claims the key inside the creation TX before inserting the order; matching `requestHash` replays the saved response, differing hash returns `409`, and failures roll back the claim.
14. **How does an expired worker claim prevent stale processing?** Every claim receives a unique `claimToken`. When a lease expires and Worker B reclaims the job with a new token, Worker A's write TX checks `WHERE id = :id AND claim_token = :oldToken` alongside inserting the offer — failing with zero rows and rolling back cleanly.
15. **Why publish successful tracking notifications after commit?** `@TransactionalEventListener(AFTER_COMMIT)` guarantees customers never receive phantom status or assignment events for transactions that subsequently roll back. (Redis location events publish directly after Redis succeeds because no PG TX is active.)
16. **How is capacity released exactly once?** `AssignmentService` executes a conditional `UPDATE ... WHERE ended_at IS NULL`. The `V5` `assignment_load` trigger fires only when an active row (`OLD.ended_at IS NULL`) closes to `NEW.ended_at IS NOT NULL`, decrementing `active_orders` once (guarded by `active_orders > 0` / `P7002`). Repeated conditional closes touch `0` rows, and direct edits to closed rows fail with `P7004`.
17. **How does the system handle AI provider failures?** Enforces timeouts and catches `429`/`5xx`/grounding failures outside any DB TX, returning a deterministic fallback summary built strictly from verified PostgreSQL evidence (`aiUsed = false`, `grounded = true`).
18. **Why verify payment signatures against the original raw request body?** JSON parsing and re-serialization alters whitespace, key ordering, or number formatting, breaking HMAC-SHA256 verification and exposing the parser to unauthenticated malformed payloads.
19. **How does the application recover from a worker crash?** `dispatch_jobs` rows persist in PostgreSQL with `claimExpiresAt` leases; a recovery sweep resets expired `PROCESSING` jobs to `PENDING`, clearing stale tokens so healthy workers reclaim them safely.
20. **Which operations must share one database transaction?** (a) `createOrder`: key claim + order + items + payment + history + stored response; (b) `markReady`: `READY` transition + history + `dispatch_jobs` enqueue; (c) `acceptOffer`: lock/verify + capacity increment + assignment insert + offer `ACCEPTED`; (d) `expireOffer`: mark `EXPIRED` + enqueue retry; (e) `cancelOrder`: cancel + invalidate offers + cancel jobs + close assignment + release capacity; (f) `markDelivered`: `DELIVERED` + close assignment + release capacity + history.

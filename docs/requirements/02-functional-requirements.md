# Tomato Live — Functional Requirements Specification

> [!NOTE]
> **Authoritative Source & Classification Notice:** Because no standalone competition problem statement file is stored inside this repository, requirements below trace back to the Phase 01 Problem Analysis and the Phase 02 Roadmap Specification. Each requirement is explicitly classified as **Mandatory** (`M1`–`M7`, `ENG`), **Derived** (necessary architectural/security behaviour inferred from mandatory goals), **Proposed** (initial policy awaiting brief confirmation), **Good-to-Have** (`G1`–`G2`), or **Bonus** (`B1`–`B3`).

## 1. Requirement Inventory

### 1.1 Mandatory Competition Modules

| ID | Requirement Group | Marks | Verification Against Original Brief |
|---|---|---:|---|
| M1 | Authentication and authorization | 10 | Confirmed in roadmap; exact payload/claim schema pending brief verification |
| M2 | Order lifecycle and idempotency | 15 | Confirmed in roadmap; exact HTTP codes/payloads pending brief verification |
| M3 | Rider location management | 10 | Confirmed in roadmap |
| M4 | Asynchronous rider dispatch | 20 | Confirmed in roadmap |
| M5 | Live tracking and ETA | 15 | Confirmed in roadmap |
| M6 | Payment webhook processing | 10 | Confirmed in roadmap |
| M7 | AI-powered customer support | 10 | Confirmed in roadmap |
| ENG | Engineering, testing, deployment and documentation | 10 | Confirmed in roadmap (`/docs` OpenAPI + live deployment) |

### 1.2 Good-to-Have and Bonus Features

| ID | Feature | Classification | Notes on Marking Scheme |
|---|---|---|---|
| G1 | Dispatch concurrency integration tests | Good-to-Have | Supports verification of `M4` concurrency invariants |
| G2 | Order and rider simulator | Good-to-Have | Supports evaluation workload simulation (100 riders / 300 orders in 120s) |
| B1 | Order batching | Bonus | Exact bonus mark allocation is **Unresolved** — verify against original competition brief rather than assuming independent mark values |
| B2 | Surge-aware rider assignment | Bonus | Exact bonus mark allocation is **Unresolved** — verify against original competition brief |
| B3 | Rate limiting | Bonus | Exact bonus mark allocation is **Unresolved** — verify against original competition brief |

---

## 2. Functional Requirements (`FR-001` – `FR-099`)

### 2.1 Authentication and Authorization (`FR-001`–`FR-008`)

| ID | Requirement Statement | Classification / Source | Related BR / UC |
|---|---|---|---|
| FR-001 | The system shall authenticate protected API requests using signed JSON Web Tokens (JWT) containing subject identity and assigned role claims. | Mandatory (`M1`) | — |
| FR-002 | The system shall reject requests to protected endpoints that lack a valid, unexpired, and properly signed JWT with an unauthorized error response. | Mandatory (`M1`) | — |
| FR-003 | The system shall support role-based access control for four distinct roles: `CUSTOMER`, `RESTAURANT`, `RIDER`, and `ADMIN`. | Mandatory (`M1`) | — |
| FR-004 | The system shall deny access with a forbidden error response when an authenticated caller invokes an endpoint outside their assigned role permissions. | Mandatory (`M1`) | — |
| FR-005 | The system shall enforce object-level ownership checks so a `CUSTOMER` can access or mutate only orders they own. | Mandatory (`M1`) / Derived | BR-01, BR-16 |
| FR-006 | The system shall enforce object-level ownership checks so a `RESTAURANT` user can view and act only on orders belonging to their restaurant. | Mandatory (`M1`) / Derived | BR-02 |
| FR-007 | The system shall enforce object-level ownership checks so a `RIDER` user can update only their own location and view or act only on their own delivery offers and active assignments. | Mandatory (`M1`) / Derived | BR-07 |
| FR-008 | The system shall allow `ADMIN` users cross-resource read access for operational monitoring and authorized pre-pickup administrative interventions. | Derived (`M1`) / Proposed | — |

### 2.2 Order Management (`FR-009`–`FR-025`)

| ID | Requirement Statement | Classification / Source | Related BR / UC |
|---|---|---|---|
| FR-009 | The system shall allow an authenticated `CUSTOMER` to create an order specifying a single restaurant, order items, and delivery coordinates. | Mandatory (`M2`) | BR-01, BR-02, AS-04, AS-05, UC-01 |
| FR-010 | The system shall validate that the referenced restaurant exists and order items/quantities are valid before persisting a new order. | Derived (`M2`) | BR-02, UC-01 |
| FR-011 | The system shall require an idempotency key on order creation requests and scope idempotency uniqueness to the authenticated `CUSTOMER`. | Mandatory (`M2`) | BR-13, UC-01 |
| FR-012 | The system shall return the previously created order representation without creating a duplicate order when a `CUSTOMER` retries order creation with an existing idempotency key and equivalent payload. | Mandatory (`M2`) | BR-13, UC-01 |
| FR-013 | The system shall reject an order creation request with a conflict error when a `CUSTOMER` reuses an existing idempotency key with a materially different request payload. | Derived (`M2`) | BR-13, UC-01 |
| FR-014 | The system shall initialize every newly created order in the `PLACED` status with an unpaid payment state. | Mandatory (`M2`) | BR-03, BR-04, UC-01 |
| FR-015 | The system shall maintain separate, explicit lifecycle states for the Order (`PLACED`, `ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED`), Payment, Delivery Offer, and Rider Assignment entities. | Derived (`M2`, `M4`, `M6`) | BR-04 |
| FR-016 | The system shall allow an authenticated `CUSTOMER` to retrieve full details of an order they own and list their own orders. | Mandatory (`M2`) | BR-01, UC-02 |
| FR-017 | The system shall allow an authenticated `RESTAURANT` user to view orders directed to their restaurant. | Mandatory (`M2`) | BR-02, UC-07 |
| FR-018 | The system shall allow a `RESTAURANT` user to transition an order from `PLACED` to `ACCEPTED` only after payment has been confirmed. | Mandatory (`M2`, `M6`) | BR-03, BR-04, UC-08 |
| FR-019 | The system shall reject a restaurant acceptance attempt when the order is not in `PLACED` status or when payment is not confirmed. | Mandatory (`M2`, `M6`) | BR-03, BR-04, UC-08 |
| FR-020 | The system shall allow a `RESTAURANT` user to transition an order they accepted from `ACCEPTED` to `READY`. | Mandatory (`M2`) | BR-04, BR-05, UC-09 |
| FR-021 | The system shall allow the assigned `RIDER` to transition an assigned `READY` order to `PICKED_UP`. | Mandatory (`M2`) | BR-04, UC-14 |
| FR-022 | The system shall allow the assigned `RIDER` to transition a `PICKED_UP` order to `DELIVERED`. | Mandatory (`M2`) | BR-04, UC-15 |
| FR-023 | The system shall reject any status transition not defined as a legal transition in the order state machine. | Mandatory (`M2`) | BR-04 |
| FR-024 | The system shall allow `CUSTOMER` cancellation while an order is in `PLACED` status and `RESTAURANT` or `ADMIN` cancellation prior to `PICKED_UP`, transitioning the order to `CANCELLED`. | Proposed (`M2`) | BR-04, BR-18, UC-03, UC-10, UC-19 |
| FR-025 | The system shall reject cancellation requests for orders in `PICKED_UP`, `DELIVERED`, or `CANCELLED` status. | Proposed (`M2`) | BR-04, UC-03, UC-10, UC-19 |

### 2.3 Payment Management (`FR-026`–`FR-037`)

| ID | Requirement Statement | Classification / Source | Related BR / UC |
|---|---|---|---|
| FR-026 | The system shall expose a payment webhook endpoint (`POST /api/payments/webhook` or contract-equivalent) to receive asynchronous payment notifications from the Payment Provider. | Mandatory (`M6`) | UC-20 |
| FR-027 | The system shall compute and verify an HMAC-SHA256 signature over the raw webhook payload using a configured shared secret before processing any payment event. | Mandatory (`M6`) | UC-20, UC-23 |
| FR-028 | The system shall reject payment webhook requests with missing, malformed, or invalid HMAC-SHA256 signatures using an authentication/authorization error without altering order or payment state. | Mandatory (`M6`) | UC-20, UC-23 |
| FR-029 | The system shall validate webhook freshness or replay-protection metadata (such as timestamp window and/or unique event identifier) to prevent replay attacks. | Derived (`M6`) | BR-14, UC-20, UC-23 |
| FR-030 | The system shall process duplicate delivery of the same valid payment event idempotently without re-confirming payment or duplicating downstream actions. | Mandatory (`M6`) | BR-14, UC-20 |
| FR-031 | The system shall record a verified payment notification as a confirmed payment state for the target order when the provider reports payment success. | Mandatory (`M6`) | BR-03, UC-20, UC-24 |
| FR-032 | The system shall keep the order unpaid and prevent restaurant acceptance when a payment notification indicates failure or invalid status. | Mandatory (`M6`) | BR-03, UC-20, UC-24 |
| FR-033 | The system shall allow a subsequent valid payment event to confirm payment for an unpaid `PLACED` order after a prior unsuccessful payment attempt. | Derived (`M6`) | BR-03, UC-20 |
| FR-034 | The system shall store monetary amounts using deterministic integer minor units (subject to evaluation API contract verification). | Proposed (`M2`, `M6`) | AS-10 |
| FR-035 | The system shall reject payment confirmation transitions for orders already in `CANCELLED` status and log the late event for reconciliation without reviving the order. | Derived (`M6`) | BR-04, BR-14, BR-18, UC-20 |
| FR-036 | The system shall audit-log every accepted and rejected payment webhook attempt with event ID, order reference, verification outcome, and timestamp. | Derived (`M6`, `ENG`) | — |
| FR-037 | The system shall treat refund execution on cancelled paid orders as an unresolved policy hook rather than inventing an unapproved refund provider integration. | Proposed / Unresolved | — |

### 2.4 Rider Location Management (`FR-038`–`FR-046`)

| ID | Requirement Statement | Classification / Source | Related BR / UC |
|---|---|---|---|
| FR-038 | The system shall allow an authenticated `RIDER` to submit live geographic coordinates (`latitude`, `longitude`) and availability updates while online. | Mandatory (`M3`) | UC-11 |
| FR-039 | The system shall validate submitted rider coordinates for valid geographic bounds (`latitude` in `[-90, 90]`, `longitude` in `[-180, 180]`) and reject invalid payloads. | Derived (`M3`) | UC-11 |
| FR-040 | The system shall ingest rider location updates every 5 seconds independently of whether the rider currently holds an active delivery assignment. | Mandatory (`M3`) | UC-11 |
| FR-041 | The system shall update and persist each rider's latest known location and last-seen heartbeat timestamp upon receiving a valid location update. | Mandatory (`M3`) | BR-10, UC-11 |
| FR-042 | The system shall mark a rider as `OFFLINE` (or ineligible) when no valid location heartbeat has been received within the preceding 60 seconds. | Mandatory (`M3`) | BR-10, BR-11, UC-17 |
| FR-043 | The system shall mark a rider as `ONLINE` and eligible for freshness checks when they resume submitting valid location updates. | Derived (`M3`) | BR-10, BR-11, UC-11 |
| FR-044 | The system shall track each rider's active assignment count against their configured maximum capacity (proposed default: `2`). | Mandatory (`M3`, `M4`) | BR-08, AS-02 |
| FR-045 | The system shall expose geospatial search capability to query `ONLINE` riders with fresh locations (`< 60s`) and remaining capacity (`active_count < max_capacity`) sorted by proximity to a restaurant pickup point. | Mandatory (`M3`, `M4`) | BR-10, BR-11, AS-01, AS-03 |
| FR-046 | The system shall allow `ADMIN` users to monitor current rider availability, freshness timestamps, and active capacity utilization. | Derived (`M3`) | UC-17 |

### 2.5 Asynchronous Dispatch (`FR-047`–`FR-067`)

| ID | Requirement Statement | Classification / Source | Related BR / UC |
|---|---|---|---|
| FR-047 | The system shall enqueue an asynchronous dispatch job when an order transitions to `READY` without blocking the restaurant's HTTP request on rider discovery or offer responses. | Mandatory (`M4`) | BR-05, BR-06, UC-09, UC-25 |
| FR-048 | The system shall restrict dispatch eligibility strictly to orders in `READY` status that have no active rider assignment and are not `CANCELLED`. | Mandatory (`M4`) | BR-05, BR-07, BR-18, UC-25 |
| FR-049 | The system shall process dispatch jobs asynchronously in background workers to match orders to riders. | Mandatory (`M4`) | BR-06 |
| FR-050 | The system shall handle duplicate dispatch queue messages for the same order idempotently so duplicate offers or assignments are never created. | Derived (`M4`) | BR-07 |
| FR-051 | The system shall recover dispatch processing automatically if a worker crashes mid-dispatch via queue redelivery or scheduled sweep without stranding eligible `READY` orders. | Derived (`M4`) | BR-05, BR-06 |
| FR-052 | The system shall select the nearest eligible rider (`ONLINE`, last heartbeat `< 60s`, remaining capacity `> 0`, within configurable search radius — proposed default `5 km`) for an unassigned `READY` order. | Mandatory (`M4`) | BR-08, BR-10, BR-11, AS-01 |
| FR-053 | The system shall create a time-bound delivery offer for the selected rider with an expiration timestamp exactly 30 seconds after creation. | Mandatory (`M4`) | BR-09 |
| FR-054 | The system shall allow an authenticated `RIDER` to view their active, unexpired delivery offers. | Mandatory (`M4`) | UC-12 |
| FR-055 | The system shall allow an authenticated `RIDER` to accept or reject a delivery offer assigned to them. | Mandatory (`M4`) | UC-13 |
| FR-056 | The system shall validate on offer acceptance that the offer belongs to the requesting rider, is in `PENDING` state, and has not exceeded its 30-second TTL. | Mandatory (`M4`) | BR-09, BR-12, UC-13, UC-26 |
| FR-057 | The system shall reject acceptance of any expired, cancelled, or previously closed offer. | Mandatory (`M4`) | BR-12, UC-13, UC-26 |
| FR-058 | The system shall verify atomically during offer acceptance that the target order is still `READY`, not `CANCELLED`, and has no active rider assignment. | Mandatory (`M4`) | BR-05, BR-07, BR-18, UC-13, UC-26 |
| FR-059 | The system shall verify and reserve rider capacity atomically during offer acceptance so concurrent acceptances by a rider with one remaining slot cannot exceed capacity. | Mandatory (`M4`) | BR-08, UC-13, UC-27 |
| FR-060 | The system shall commit the single active rider assignment using concurrency-safe locking or atomic conditional updates so two concurrent acceptances can never assign two riders to the same order. | Mandatory (`M4`) | BR-07, UC-13 |
| FR-061 | The system shall transition a `PENDING` offer to `EXPIRED` when no acceptance occurs within 30 seconds, or to `REJECTED` when declined by the rider. | Mandatory (`M4`) | BR-09, BR-12 |
| FR-062 | The system shall exclude the rejecting/timed-out rider on immediate next candidate selection and redispatch to the next eligible rider while the order remains `READY` and unassigned. | Mandatory (`M4`) | AS-06 |
| FR-063 | The system shall wait for a configurable backoff delay before retrying rider discovery when no eligible rider is available, avoiding tight immediate spin loops. | Derived (`M4`) | AS-06 |
| FR-064 | The system shall keep unassigned `READY` orders eligible for bounded/backoff dispatch retries until assigned or cancelled. | Proposed (`M4`) | AS-06 |
| FR-065 | The system shall invalidate any open `PENDING` delivery offers for an order upon rider assignment or order cancellation. | Derived (`M4`) | BR-07, BR-18, UC-03, UC-10, UC-19 |
| FR-066 | The system shall release the assigned rider's reserved capacity slot **exactly once** when the order transitions to `DELIVERED`. | Mandatory (`M4`) | BR-15, UC-15 |
| FR-067 | The system shall release the assigned rider's reserved capacity slot **exactly once** if a rider-assigned order is validly cancelled prior to `PICKED_UP`. | Proposed (`M4`) | BR-15, BR-18, UC-03, UC-10, UC-19 |

### 2.6 Live Tracking and ETA (`FR-068`–`FR-076`)

| ID | Requirement Statement | Classification / Source | Related BR / UC |
|---|---|---|---|
| FR-068 | The system shall expose a live tracking endpoint/channel (`GET /api/orders/{id}/track` or contract-equivalent) for authorized customers to receive delivery updates. | Mandatory (`M5`) | BR-16, UC-04 |
| FR-069 | The system shall enforce that a `CUSTOMER` can subscribe to or query tracking updates only for orders they own. | Mandatory (`M1`, `M5`) | BR-16, UC-04 |
| FR-070 | The system shall withhold rider-specific location tracking prior to rider assignment so customers cannot track unrelated or unassigned riders. | Mandatory (`M5`) | BR-16, UC-04 |
| FR-071 | The system shall stream or return the assigned rider's latest coordinates and order status once an active rider assignment exists. | Mandatory (`M5`) | UC-04 |
| FR-072 | The system shall calculate an initial and dynamically updated Estimated Time of Arrival (ETA) when sufficient location data exists for an active assignment. | Mandatory (`M5`) | AS-09, UC-05, UC-28 |
| FR-073 | The system shall compute ETA using route-leg geographic distance (rider-to-restaurant then restaurant-to-customer prior to pickup, or rider-to-customer after pickup) and a configurable average speed. | Proposed (`M5`) | AS-03, AS-09, UC-28 |
| FR-074 | The system shall recalculate ETA whenever a fresh location update is ingested for a rider carrying active assignments. | Mandatory (`M5`) | UC-28 |
| FR-075 | The system shall propagate updated rider location and ETA to authorized live tracking clients promptly after ingestion. | Mandatory (`M5`) | UC-04, UC-05 |
| FR-076 | The system shall terminate order-specific live rider tracking once the order reaches `DELIVERED` or `CANCELLED`. | Mandatory (`M5`) | BR-04, BR-16, UC-04 |

### 2.7 AI Customer Support (`FR-077`–`FR-086`)

| ID | Requirement Statement | Classification / Source | Related BR / UC |
|---|---|---|---|
| FR-077 | The system shall expose an AI customer support endpoint (`POST /api/support/ask` or contract-equivalent) accessible to authenticated `CUSTOMER` users. | Mandatory (`M7`) | UC-06 |
| FR-078 | The system shall enforce order ownership authorization before retrieving order details for an AI support query so a customer cannot query another customer's order. | Mandatory (`M1`, `M7`) | BR-16, BR-17, UC-06, UC-29 |
| FR-079 | The system shall retrieve actual order status, payment status, assignment status, timestamps, and ETA from authoritative backend records before generating a support response. | Mandatory (`M7`) | BR-17, UC-06, UC-29 |
| FR-080 | The system shall pass verified backend order context to the AI provider to generate a grounded natural-language answer. | Mandatory (`M7`) | BR-17, UC-22 |
| FR-081 | The system shall constrain AI responses to factual backend order state and explicitly prohibit fabricating statuses, rider details, or ETAs when data is unavailable. | Mandatory (`M7`) | BR-17, UC-22 |
| FR-082 | The system shall classify delivery delays when a customer inquires about a late order by analyzing stage timestamps (e.g., preparation delay, rider search delay, transit delay). | Derived (`M7`) | UC-18, UC-30 |
| FR-083 | The system shall expose delay classification insights for `ADMIN` operational monitoring. | Derived (`M7`) | UC-18 |
| FR-084 | The system shall degrade gracefully when the external AI provider is unavailable or times out by returning a deterministic factual summary derived from backend order records. | Derived (`M7`) | BR-17, UC-06 |
| FR-085 | The system shall sanitize user prompts and avoid exposing internal secrets, system prompts, or cross-customer data in AI support responses. | Derived (`M1`, `M7`) | BR-16 |
| FR-086 | The system shall log AI support requests, grounding retrieval outcomes, and fallback activations without logging sensitive credentials. | Derived (`M7`, `ENG`) | — |

### 2.8 Evaluation and Administration (`FR-087`–`FR-095`)

| ID | Requirement Statement | Classification / Source | Related BR / UC |
|---|---|---|---|
| FR-087 | The system shall provide an evaluation actor provisioning/lookup endpoint (`/api/eval/actors` or contract-equivalent) to supply or bootstrap test actors for automated evaluation. | Mandatory (`ENG`) | UC-21 |
| FR-088 | The system shall restrict access to `/api/eval/actors` using an explicit environment/configuration toggle (and optional evaluation secret/admin guard) so it cannot be abused in disabled production modes. | Derived (`M1`, `ENG`) | UC-21 |
| FR-089 | The system shall serve interactive OpenAPI / Swagger documentation at `/docs` describing all public and authenticated API endpoints. | Mandatory (`ENG`) | — |
| FR-090 | The system shall allow `ADMIN` users to view and filter live order states, active assignments, and failure/delay indicators across the platform. | Derived (`M2`, `ENG`) | UC-16 |
| FR-091 | The system shall allow `ADMIN` users to view rider availability status, online/offline state, last-seen timestamps, and current capacity load. | Derived (`M3`, `ENG`) | UC-17 |
| FR-092 | The system shall allow `ADMIN` users to execute pre-pickup administrative order cancellations with audit logging. | Proposed (`M2`) | BR-15, BR-18, UC-19 |
| FR-093 | The system shall preserve assigned rider monitoring without creating duplicate assignments if an assigned rider becomes silent for `>= 60` seconds. | Proposed (`M3`, `M4`) | BR-07, BR-10, AS-08 |
| FR-094 | The system shall expose health and readiness endpoints for deployment verification and container orchestration checks. | Derived (`ENG`) | — |
| FR-095 | The system shall log structured request/dispatch correlation identifiers to support operational diagnostics and the 20-minute walkthrough. | Derived (`ENG`) | — |

### 2.9 Optional Features (`FR-096`–`FR-099`)

| ID | Requirement Statement | Classification / Source | Related BR / UC |
|---|---|---|---|
| FR-096 | The system should include automated dispatch concurrency integration tests verifying single-assignment and rider-capacity invariants under parallel offer acceptances. | Good-to-Have (`G1`) | BR-07, BR-08 |
| FR-097 | The system should provide an automated order and rider simulator capable of generating at least 100 moving riders and 300 orders over 120 seconds for load verification. | Good-to-Have (`G2`) | — |
| FR-098 | The system may support order batching and surge-aware rider assignment optimizations without violating rider capacity limits or single-assignment invariants. | Bonus (`B1`, `B2`) | BR-07, BR-08 |
| FR-099 | The system may enforce configurable API rate limiting across public and authenticated endpoints to protect backend stability under burst traffic. | Bonus (`B3`) | — |

---

## 3. Acceptance Criteria (`AC-01` – `AC-16`)

> [!IMPORTANT]
> The scenarios below are **target specifications for future automated tests**, not claims that tests have been implemented or executed in Phase 02.

### 3.1 Original Competition & Core Scenarios (`AC-01`–`AC-12`)

#### AC-01: Idempotent Order Creation
- **Links:** `FR-009`, `FR-011`, `FR-012`, `FR-013`, `NFR-022`
- **Given** an authenticated `CUSTOMER` with valid restaurant and delivery payload and idempotency key `K1`
- **When** the customer submits `Place Order` twice with key `K1` and the same payload
- **Then** the system persists exactly one order in `PLACED` state and returns the same order identifier on both responses
- **And** if key `K1` is reused by the same customer with a different payload, the system rejects the second request with a conflict error.

#### AC-02: Payment Verification
- **Links:** `FR-014`, `FR-018`, `FR-019`, `FR-027`, `FR-031`, `FR-032`, `NFR-029`
- **Given** an order in `PLACED` state with unpaid payment status
- **When** a valid HMAC-SHA256 signed payment success webhook arrives
- **Then** the order's payment status becomes confirmed and the restaurant is permitted to transition the order to `ACCEPTED`
- **And** prior to payment confirmation, any restaurant attempt to accept the order is rejected.

#### AC-03: Nearest Rider Selection
- **Links:** `FR-045`, `FR-052`, `FR-053`, `NFR-003`
- **Given** an unassigned `READY` order and multiple `ONLINE` riders with fresh locations (`< 60s`) and available capacity (`active < max`)
- **When** the asynchronous dispatch worker runs rider discovery
- **Then** the system selects the nearest eligible rider within the configured search radius and creates a delivery offer with a 30-second TTL.

#### AC-04: Offer Expiration
- **Links:** `FR-053`, `FR-056`, `FR-057`, `FR-061`, `FR-062`, `NFR-005`, `NFR-024`
- **Given** a `PENDING` delivery offer sent to Rider A whose 30-second TTL has elapsed
- **When** Rider A attempts to accept the offer after expiration
- **Then** the system rejects the acceptance, marks the offer `EXPIRED`, and dispatches a new offer to the next eligible rider if the order remains `READY` and unassigned.

#### AC-05: Concurrent Assignment
- **Links:** `FR-058`, `FR-060`, `NFR-020`
- **Given** an unassigned `READY` order with concurrent acceptance attempts from two riders (or duplicated acceptance execution)
- **When** both acceptance requests execute simultaneously
- **Then** exactly one rider assignment succeeds and the conflicting acceptance is rejected
- **And** zero duplicate active rider assignments exist for the order.

#### AC-06: Rider Capacity
- **Links:** `FR-044`, `FR-059`, `NFR-021`
- **Given** a rider with maximum capacity `2` currently holding `1` active assignment and `2` open `PENDING` offers (`Offer 1` and `Offer 2`)
- **When** the rider submits acceptances for both `Offer 1` and `Offer 2` concurrently
- **Then** at most one acceptance succeeds (bringing active assignments to `2`) and the second acceptance is rejected
- **And** zero rider capacity violations occur.

#### AC-07: Offline Rider Detection
- **Links:** `FR-041`, `FR-042`, `FR-045`, `NFR-006`
- **Given** an `ONLINE` rider whose last valid location heartbeat was received `>= 60` seconds ago
- **When** freshness evaluation or geospatial dispatch discovery executes
- **Then** the rider is classified as `OFFLINE` and excluded from receiving any new delivery offers.

#### AC-08: Live Tracking
- **Links:** `FR-068`, `FR-069`, `FR-070`, `FR-071`, `FR-072`, `FR-074`, `FR-075`, `FR-076`, `NFR-004`, `NFR-028`
- **Given** an order owned by Customer A assigned to Rider R
- **When** Rider R submits a valid location update
- **Then** Customer A receives updated rider location and recalculated ETA via live tracking
- **And** another customer (Customer B) requesting tracking for Customer A's order is denied
- **And** once the order transitions to `DELIVERED` or `CANCELLED`, order-specific live tracking terminates.

#### AC-09: Payment Replay
- **Links:** `FR-029`, `FR-030`, `FR-035`, `NFR-023`
- **Given** a payment webhook event `E1` that has already been verified and applied to an order
- **When** the same webhook payload/event `E1` is replayed one or more times
- **Then** the system handles the replay idempotently without duplicate payment confirmation, duplicate state transition, or side effects.

#### AC-10: AI Grounding
- **Links:** `FR-078`, `FR-079`, `FR-080`, `FR-081`, `FR-084`, `NFR-028`
- **Given** an authenticated `CUSTOMER` asking the AI support endpoint about their order `O1`
- **When** the system processes the support request
- **Then** it verifies ownership of `O1`, retrieves authoritative backend state for `O1`, and generates a response grounded strictly in that data
- **And** if the AI provider is unavailable, it returns a factual deterministic fallback without fabricating order status or ETA.

#### AC-11: Worker Failure Recovery
- **Links:** `FR-047`, `FR-049`, `FR-050`, `FR-051`, `NFR-012`, `NFR-013`, `NFR-015`
- **Given** a `READY` order whose asynchronous dispatch worker crashes before completing rider matching or offer creation
- **When** queue visibility timeout expires or recovery sweep runs
- **Then** dispatch is safely re-executed for the unassigned `READY` order without creating duplicate offers or duplicate assignments.

#### AC-12: Capacity Release
- **Links:** `FR-022`, `FR-066`, `FR-067`, `NFR-026`
- **Given** a rider holding an active assignment for an order
- **When** the order transitions to `DELIVERED` (or is validly cancelled before `PICKED_UP` under proposed cancellation rules) and completion/cancellation handling is retried
- **Then** the rider's reserved capacity slot is released **exactly once**, preventing capacity leaks or negative active counts.

### 3.2 Derived Security & Correctness Scenarios (`AC-13`–`AC-16`)

#### AC-13: Broken Object-Level Authorization (BOLA) Prevention *(Derived)*
- **Links:** `FR-005`, `FR-006`, `FR-007`, `FR-069`, `FR-078`, `NFR-028`
- **Given** Customer B holding a valid `CUSTOMER` JWT
- **When** Customer B attempts to view, cancel, track, or ask AI support about an order owned by Customer A
- **Then** the system rejects the request with a forbidden/unauthorized error and returns zero order or rider data.

#### AC-14: Forged Payment Webhook Rejection *(Derived)*
- **Links:** `FR-027`, `FR-028`, `NFR-029`
- **Given** a payment webhook request containing an invalid or missing HMAC-SHA256 signature
- **When** the webhook is posted to the payment webhook endpoint
- **Then** the system rejects the request immediately and leaves the order's payment and lifecycle states unchanged.

#### AC-15: Evaluation Endpoint Guard *(Derived)*
- **Links:** `FR-087`, `FR-088`, `NFR-030`
- **Given** an environment configuration where evaluation actor provisioning is disabled
- **When** any client calls `/api/eval/actors`
- **Then** the system denies access or returns disabled/not-found without exposing or creating test actor credentials.

#### AC-16: Pre-Pickup Cancellation & Post-Pickup Rejection *(Derived / Proposed Policy)*
- **Links:** `FR-024`, `FR-025`, `FR-065`, `FR-067`, `NFR-025`
- **Given** an order in `READY` status with an open `PENDING` offer (or active assignment before `PICKED_UP`)
- **When** an authorized `RESTAURANT` or `ADMIN` cancels the order
- **Then** open offers are invalidated, assigned rider capacity is released once (if assigned), status becomes `CANCELLED`, and future dispatch is blocked
- **And** if the order is already `PICKED_UP`, the cancellation request is rejected.

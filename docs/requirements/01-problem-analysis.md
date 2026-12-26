# Tomato Live — Problem Statement Analysis

> [!NOTE]
> **Authoritative Source Notice:** No standalone competition problem-statement document is currently stored inside this repository. Requirements and metrics below are synthesized from the project brief provided for Phase 01 and explicitly distinguish **Confirmed** (stated in the project brief/specification), **Proposed** (initial business policy or architectural assumption pending confirmation), and **Unresolved** (policy decisions requiring stakeholder or competition-brief verification).

## 1. Project Overview

Tomato Live is a real-time, city-scale food delivery backend designed to coordinate approximately **50,000 orders per day** across customers, restaurants, payment providers, and delivery riders.

Its primary backend responsibilities are:

- **Order lifecycle management** with strict state-transition enforcement (`PLACED` → `ACCEPTED` → `READY` → `PICKED_UP` → `DELIVERED` / `CANCELLED`).
- **Authentication and authorization** across customer, restaurant, rider, and admin/support roles.
- **Payment verification** and idempotent payment webhook handling prior to restaurant acceptance.
- **Idempotent order creation** preventing duplicate orders on client retries.
- **Asynchronous order dispatch** decoupling food-readiness updates from rider discovery and offer delivery.
- **Geospatial rider discovery** to locate eligible nearby riders.
- **Concurrency-safe rider assignment** ensuring at most one active rider per order.
- **Rider capacity enforcement** preventing concurrent offer acceptances from exceeding a rider's active order limit.
- **Delivery offer management** with a 30-second acceptance window and strict expiry enforcement.
- **Real-time rider location ingestion** (every 5 seconds while online) and 60-second staleness/offline evaluation.
- **Live customer tracking** scoped strictly to authorized active assignments.
- **Dynamic ETA calculation** updated from live rider coordinates.
- **Grounded AI-powered customer support** retrieving verified backend order state rather than fabricating responses.
- **Reliability under concurrent workloads**, targeting bursty evaluation traffic (100 riders and 300 orders within two minutes).

## 2. Business Problem

Real-time food delivery backends fail when state changes, payment confirmations, and rider matching are coupled synchronously or executed without concurrency guards:

1. **Duplicate Orders and Payments:** Network retries during checkout or payment callbacks can create duplicate orders or double-processed payments unless creation and webhook ingestion are idempotent.
2. **Unpaid Fulfillment Risk:** Allowing restaurants to accept or prepare unverified orders creates financial loss and operational waste.
3. **Dispatch Blocking:** Running geospatial rider searches and offer waits inside the HTTP request thread when a restaurant marks food `READY` causes timeouts and dropped updates under load.
4. **Race Conditions in Rider Assignment:** Concurrent offer acceptances create two failure modes—multiple riders assigned to the same order, or a single rider accepting multiple concurrent offers and exceeding active capacity.
5. **Stale Rider State and Broken Tracking:** Without periodic location heartbeats (5s) and offline thresholds (60s), dispatch assigns offline riders and customers receive inaccurate ETAs or unauthorized tracking streams.
6. **Ungrounded Support Responses:** Customer support tools that do not query authoritative backend order state risk giving misleading order or delivery status information.

## 3. Project Objectives

- Enforce a deterministic, auditable order state machine from placement through delivery or cancellation.
- Protect core financial and operational invariants under concurrency: zero duplicate orders for identical idempotency keys, zero forged or duplicate payment confirmations, at most one active assignment per order, and zero rider capacity violations.
- Decouple order readiness from rider matching using asynchronous, queue-driven dispatch with bounded 30-second offers and controlled retries.
- Maintain continuous, low-latency rider location tracking and authorized, order-scoped live ETA updates for customers.
- Provide grounded AI support responses tied directly to live order records and expose OpenAPI documentation at `/docs`.

## 4. Project Scope

### 4.1 In Scope

- Backend REST/real-time APIs and business orchestration for order placement, payment verification, restaurant fulfillment updates, asynchronous dispatch, delivery offers, rider location ingestion, live tracking, ETA updates, and cancellation.
- Role-based authentication and authorization (Customer, Restaurant, Rider, Admin/Support).
- Concurrency-safe assignment and capacity reservation logic.
- Grounded AI-powered customer support backed by real order queries.
- OpenAPI specification served at `/docs` and live deployment readiness for the evaluation workload.

### 4.2 Out of Scope

- Native mobile or web frontend UI development (beyond API consumption and `/docs`).
- Third-party payment gateway implementation (simulated/verified via provider integration & webhooks).
- Complex multi-restaurant cart splitting (see AS-04).
- Automated financial refund settlement rules unless defined by the competition brief (marked Unresolved).
- Physical hardware, POS terminal, or fleet management integrations.

## 5. System Actors

| Actor | Role Classification | Primary Responsibilities |
|---|---|---|
| **Customer** | Primary External Actor | Places orders with delivery coordinates, initiates payment, receives authorized live tracking and ETA updates, interacts with AI support, and may request cancellation while `PLACED` (proposed). |
| **Tomato System** | Core System Actor | Manages authentication, idempotent order creation, payment verification, order state transitions, asynchronous dispatch, geospatial rider matching, offer lifecycle, concurrency-safe assignment, capacity tracking, ETA calculation, and grounded AI support. |
| **Payment Provider** | External Service Actor | Processes customer payment attempts and emits verifiable payment confirmation/failure callbacks. |
| **Restaurant** | Primary Partner Actor | Accepts paid orders, prepares food, marks orders `READY` for pickup, and may request pre-pickup cancellation (proposed). |
| **Rider** | Primary Operations Actor | Streams live GPS coordinates every 5 seconds while online, accepts or declines delivery offers within 30 seconds, travels to restaurant and customer, picks up, and delivers orders. |
| **Admin / Support** | Secondary Internal Role *(outside primary 5 swimlanes)* | Handles operational overrides, pre-pickup administrative cancellations (proposed), and support escalations. |

## 6. Business Workflow

![Business Workflow](../../diagrams/business/01-business-workflow.svg)

> [!NOTE]
> The source diagram at [01-business-workflow.drawio](../../diagrams/business/01-business-workflow.drawio) has been updated with the Phase 01 colour scheme, alternative/failure branches, parallel live tracking, and cancellation workflow. Because no headless Draw.io CLI executable is installed in the local environment, the embedded SVG file on disk reflects an earlier snapshot and must be manually re-exported from VS Code Draw.io Integration to match the latest diagram.

### 6.1 Main Successful Delivery Lifecycle

1. **Customer — Start:** Customer initiates an order session.
2. **Customer — Place Order:** Customer submits restaurant items and delivery coordinates (with idempotency key).
3. **Tomato System — Create Order — PLACED:** System validates the request idempotently and persists the order in `PLACED` state.
4. **Payment Provider — Process Payment:** Payment Provider executes the payment transaction.
5. **Payment Provider — Send Payment Confirmation:** Payment Provider sends a signed payment event to Tomato System.
6. **Tomato System — Valid Successful Payment?:** System verifies webhook authenticity, idempotency, and payment success. *(Branch: **Yes** → Step 7; **No** → Section 6.2.1).*
7. **Tomato System — Confirm Payment:** System records payment confirmation so the order is eligible for restaurant acceptance.
8. **Restaurant — Accept Order:** Restaurant reviews and accepts the paid order.
9. **Tomato System — Update Status — ACCEPTED:** System transitions the order from `PLACED` to `ACCEPTED`.
10. **Restaurant — Prepare Food:** Restaurant prepares the order items.
11. **Restaurant — Mark Food Ready:** Restaurant signals preparation completion.
12. **Tomato System — Update Status — READY:** System transitions the order to `READY`.
13. **Tomato System — Initiate Asynchronous Dispatch:** System enqueues an asynchronous dispatch job without blocking the restaurant request.
14. **Tomato System — Find Nearest Eligible Rider:** Dispatch worker queries online riders with fresh locations, available capacity, and proximity within search radius.
15. **Tomato System — Rider Available?:** System checks whether an eligible rider was found. *(Branch: **Yes** → Step 16; **No** → Section 6.2.2).*
16. **Tomato System — Send Delivery Offer:** System creates a time-bound offer (30-second TTL) and dispatches it to the selected rider.
17. **Rider — Accept Within 30 Seconds?:** Rider responds before the 30-second timeout expires. *(Branch: **Yes** → Step 18; **No** → Section 6.2.3).*
18. **Tomato System — Offer Valid and Capacity Available?:** System atomically verifies that the offer is unexpired, the order is still unassigned/eligible, and the rider has available capacity. *(Branch: **Yes** → Step 19; **No** → Section 6.2.4).*
19. **Tomato System — Confirm Rider Assignment:** Concurrency-safe operation commits the single active assignment and reserves one unit of rider capacity.
20. **Rider — Travel to Restaurant:** Assigned rider navigates to the restaurant pickup location.
21. **Rider — Pick Up Order:** Rider collects the order from the restaurant.
22. **Tomato System — Update Status — PICKED_UP:** System transitions the order to `PICKED_UP`.
23. **Rider — Travel to Customer:** Rider navigates to the customer delivery coordinates.
24. **Rider — Deliver Order:** Rider hands over the order to the customer.
25. **Tomato System — Update Status — DELIVERED:** System transitions the order to `DELIVERED`.
26. **Tomato System — Release Rider Capacity:** System releases the rider's reserved capacity slot exactly once and terminates order-specific tracking.
27. **Customer — Order Completed:** Lifecycle terminates successfully.

### 6.2 Alternative and Failure Paths

1. **Invalid or Unsuccessful Payment (`No` at Step 6):**
   - Keep the order unpaid and block restaurant acceptance.
   - Await a subsequent valid payment event (re-entering `Process Payment`) or applicable cancellation (`Unpaid Order Cancelled`).
2. **No Eligible Rider Available (`No` at Step 15):**
   - Wait for a configured backoff/cooldown interval before retrying discovery (no uncontrolled tight retry loop).
   - Verify the order remains eligible (`READY` and uncancelled) before returning to `Find Nearest Eligible Rider`; otherwise stop dispatch.
3. **Delivery Offer Rejected or Expired (`No` at Step 17):**
   - Explicitly expire or close the outstanding offer so late acceptance is rejected.
   - Re-check order eligibility and find the next eligible rider (`Find Nearest Eligible Rider`).
4. **Invalid Acceptance or Insufficient Rider Capacity (`No` at Step 18):**
   - Reject the acceptance attempt and prevent duplicate assignment or capacity overflow.
   - Verify whether the order is still eligible and unassigned; if so, redispatch to `Find Nearest Eligible Rider`, otherwise stop dispatch.

### 6.3 Parallel Live Tracking (Non-Blocking Recurring Flow)

Tracking runs concurrently and independently of the sequential order workflow:

- **Rider — Send Location Every 5s While Online:** Online riders transmit coordinates every 5 seconds regardless of whether they hold an active delivery.
- **Tomato System — Update Latest Rider Location:** System ingests and stores the latest rider position.
- **Tomato System — Evaluate Availability & Location Freshness:** Riders silent for 60 seconds or more are marked offline and excluded from new dispatch offers.
- **Tomato System — Recalculate Delivery ETA:** Executed only when the rider has an active, authorized assignment.
- **Customer — Receive Authorized Live Tracking Updates:** Enabled only after rider assignment, scoped strictly to the customer's own order, and terminated upon `DELIVERED` or `CANCELLED`.

### 6.4 Cancellation Workflow *(Proposed Initial Business Policy)*

> [!IMPORTANT]
> The cancellation thresholds below represent a **Proposed** initial business policy unless explicitly confirmed by the competition brief. **Refund handling is currently Unresolved** and is not invented here.

- **Permitted Initiators:** Customer cancellation while the order is `PLACED` *(Proposed)*; Restaurant or Admin cancellation before `PICKED_UP` *(Proposed)*.
- **State & Authorization Validation:** Tomato System checks actor authorization and verifies the order has not reached `PICKED_UP` or terminal states. Requests after pickup are rejected.
- **Cleanup on Valid Cancellation:**
  - Invalidate any outstanding delivery offers and block further dispatch (`BR-18`).
  - If a rider is already assigned, release assigned rider capacity **exactly once** (`BR-15` principle).
  - Transition order status to `CANCELLED` and terminate active customer tracking.
- **Unresolved Policy Decision:** Whether payment refunds on post-payment cancellation are automatic, partial, manual, or time-windowed must be confirmed from the competition specification or evaluation contract.

## 7. Business Rules

Classification legend: **Confirmed** (explicitly grounded in the provided Tomato Live requirements), **Proposed** (initial engineering/business policy pending competition-brief verification), **Unresolved** (requires authoritative clarification).

| ID | Business Rule | Classification | Rationale / Notes |
|---|---|---|---|
| BR-01 | Every order must belong to a customer. | Confirmed | Core entity ownership and tracking authorization (`BR-16`). |
| BR-02 | Every order must belong to a restaurant. | Confirmed | Required for restaurant acceptance and pickup routing (`AS-03`, `AS-04`). |
| BR-03 | An order must be paid before restaurant acceptance. | Confirmed | Prevents unverified fulfillment and payment bypass. |
| BR-04 | An order must follow legal status transitions. | Confirmed | Enforces deterministic `PLACED` → `ACCEPTED` → `READY` → `PICKED_UP` → `DELIVERED` / `CANCELLED` flow. |
| BR-05 | Only `READY` orders are eligible for dispatch. | Confirmed | Aligns rider arrival with prepared food and prevents premature dispatch. |
| BR-06 | Dispatch must execute asynchronously. | Confirmed | Queue-driven decoupling from `READY` status transition. |
| BR-07 | An order may have at most one active rider assignment. | Confirmed | Concurrency-safe assignment invariant. |
| BR-08 | Rider capacity must never be exceeded. | Confirmed | Atomic capacity check and reservation required during offer acceptance. |
| BR-09 | A delivery offer remains valid for 30 seconds. | Confirmed | Fixed acceptance timeout before offer expiry and redispatch. |
| BR-10 | Riders silent for 60 seconds become offline. | Confirmed | Freshness threshold based on 5-second location heartbeat. |
| BR-11 | Offline riders cannot receive new offers. | Confirmed | Prevents dispatching orders to unreachable or stale riders. |
| BR-12 | Expired offers cannot be accepted. | Confirmed | Strict TTL validation on rider acceptance. |
| BR-13 | Duplicate order requests must not create duplicate orders. | Confirmed | Idempotent order creation requirement. |
| BR-14 | Duplicate payment events must not cause duplicate processing. | Confirmed | Idempotent webhook/payment verification requirement. |
| BR-15 | Delivery completion must release rider capacity exactly once. | Confirmed | Prevents capacity leaks or negative capacity drift on retries. |
| BR-16 | Customers may track only their own orders. | Confirmed | Strict ownership authorization on live tracking and ETA endpoints. |
| BR-17 | AI support must retrieve actual order information. | Confirmed | Grounded AI requirement preventing fabricated order responses. |
| BR-18 | Cancelled orders cannot receive new assignments. | Confirmed | Prevents late dispatch workers or offer acceptances from assigning cancelled orders. |

*Note on Proposed Cancellation Rules:* Customer cancellation limited to `PLACED` and Restaurant/Admin cancellation permitted before `PICKED_UP` are **Proposed** rules subject to confirmation against the competition API contract.

## 8. Constraints

> [!NOTE]
> Because the original competition problem statement file is not present in the workspace, items below reflect the constraints stated in the Phase 01 brief and are marked **Needs Brief Verification** where external competition rules govern exact parameters.

| Category | Constraint | Status |
|---|---|---|
| Delivery Team | Solo development | Confirmed (Project Brief) |
| Repository Policy | Public repository created after problem statement unlock | Confirmed (Project Brief; Needs Brief Verification) |
| Deployment | Live deployment requirement | Confirmed (Project Brief) |
| Daily Scale | Approximately 50,000 orders per day within a city | Confirmed |
| Location Interval | 5-second rider location update interval | Confirmed |
| Offline Threshold | 60-second rider offline threshold | Confirmed |
| Offer Timeout | 30-second delivery offer timeout | Confirmed |
| Dispatch Model | Asynchronous queue-driven dispatch | Confirmed |
| API Compatibility | Exact evaluation API contracts | Needs Brief Verification (Contract not in repo yet) |
| Evaluation Workload | 100 riders and 300 orders in two minutes | Confirmed (Project Brief; Needs Brief Verification) |
| API Documentation | OpenAPI documentation available at `/docs` | Confirmed |
| Presentation | 20-minute technical walkthrough | Confirmed (Project Brief) |
| Deadline | 27 December 2026, 11:59 PM IST | Confirmed (Project Brief) |

## 9. Assumptions

### 9.1 Proposed Functional & Operational Assumptions

| ID | Assumption | Status | Impact if Changed |
|---|---|---|---|
| AS-01 | Configurable initial rider search radius of 5 km. | Proposed | Adjusts geospatial query radius or progressive radius expansion logic. |
| AS-02 | Default rider capacity of two concurrent orders. | Proposed | Configurable per-rider or global capacity threshold in assignment checks. |
| AS-03 | Restaurant location is the pickup location. | Confirmed / Proposed | Eliminates separate pickup address modeling unless ghost kitchens require overrides. |
| AS-04 | Each order belongs to one restaurant. | Confirmed / Proposed | Multi-restaurant cart splitting would require parent/sub-order decomposition. |
| AS-05 | Delivery coordinates are provided during order creation. | Proposed | Required upfront for distance-based ETA and geospatial tracking. |
| AS-06 | Unassigned `READY` orders remain eligible for retries. | Proposed | Requires max-retry timeout or escalation policy if never matched. |
| AS-07 | Restaurant acceptance occurs after successful payment. | Confirmed | Matches `BR-03`; unpaid orders cannot be accepted. |
| AS-08 | An assigned rider going offline triggers monitoring without automatic duplicate reassignment. | Proposed | Preserves `BR-07` (`<= 1` active assignment) while alerting operations. |
| AS-09 | Initial ETA estimation uses geographical distance and configurable average speed. | Proposed | Avoids external routing API latency/cost while remaining extensible. |
| AS-10 | Monetary values use integer minor units, subject to API contract verification. | Proposed | Prevents floating-point rounding drift; must align with exact evaluation JSON schema. |

### 9.2 Unresolved Decisions & Potential Contradictions

- **Refund Policy on Cancellation:** Whether customer or restaurant cancellations trigger automatic refunds, partial refunds, or manual reconciliation is **Unresolved** and not invented.
- **Exact Evaluation API Contracts:** Specific endpoint paths, payload fields, authentication headers, and WebSocket/SSE formats are unavailable in the repo and must be verified before Phase 04 API design.
- **Unmatched Order Max-Retry Horizon:** `AS-06` keeps unassigned `READY` orders eligible for retries, but an upper time limit before auto-cancellation or admin alert is **Unresolved**.
- **JDK Version Mismatch in Local Environment:** Target tooling specifies Java JDK 21, while the local machine currently has JDK 25.0.1 installed (JDK 21 missing).

## 10. Edge Cases

| ID | Scenario | Triggering Condition | Expected Business Behaviour | Protected Invariant | Related Rules | Unresolved Policy Decision |
|---|---|---|---|---|---|---|
| EC-01 | Duplicate order creation request | Client retries `Place Order` with the same idempotency key due to timeout or double-click. | Return the existing order representation without creating a second order or charging twice. | At most one order per idempotency key. | BR-13, BR-01, BR-02 | Idempotency key TTL / payload-mismatch response code (verify against API contract). |
| EC-02 | Two riders accepting the same order concurrently | Two riders receive sequential/overlapping offers or race on acceptance before expiry. | First atomic transaction claims the assignment; the second is rejected cleanly. | At most one active rider assignment per order. | BR-07, BR-08 | Exact HTTP conflict status (`409` vs `400`) per evaluation API contract. |
| EC-03 | Rider with one remaining slot accepting two offers concurrently | Rider at `(capacity - 1)` submits two parallel acceptances for different orders. | Atomic capacity check allows one acceptance and rejects the second without overflowing capacity. | Active rider assignments <= rider capacity. | BR-08, BR-07 | None. |
| EC-04 | Acceptance after offer expiration | Rider attempts to accept an offer after the 30-second TTL has elapsed. | Reject acceptance; mark/keep offer expired; order continues redispatch if still eligible. | Expired offers cannot create assignments. | BR-09, BR-12 | None. |
| EC-05 | No eligible rider within search radius | Geospatial discovery finds zero online, fresh, under-capacity riders within initial radius. | Wait for backoff interval and retry only while order remains `READY` and uncancelled. | Only eligible riders receive offers; no tight spin loop. | BR-05, BR-10, BR-11, AS-01, AS-06 | Whether search radius expands progressively and maximum retry timeout before escalation. |
| EC-06 | All eligible riders ignoring offers | Every contacted rider rejects or times out after 30 seconds. | Expire each offer on timeout and select the next eligible rider; wait and retry if candidate pool exhausts. | Offer exclusivity and bounded TTL per attempt. | BR-09, BR-12, AS-06 | Cooldown window before re-offering to a rider who previously rejected the same order. |
| EC-07 | Duplicate payment webhook | Payment provider delivers the same successful payment event multiple times. | Acknowledge idempotently without re-confirming payment or re-triggering downstream state changes. | Payment processed/confirmed at most once per order. | BR-14, BR-03, BR-04 | None. |
| EC-08 | Payment webhook arriving after cancellation | Delayed payment confirmation arrives after an order has transitioned to `CANCELLED`. | Reject state progression to paid/accepted; keep order `CANCELLED` and flag for reconciliation. | Cancelled orders cannot re-enter fulfillment or dispatch. | BR-04, BR-14, BR-18 | Automatic refund vs manual reconciliation workflow (Unresolved). |
| EC-09 | Restaurant attempting to accept an unpaid order | Restaurant invokes accept while order is still `PLACED` and unpaid. | Reject transition and keep order in `PLACED` unpaid state. | No fulfillment without verified payment. | BR-03, BR-04 | None. |
| EC-10 | Cancellation occurring concurrently with rider acceptance | Cancellation request and rider offer acceptance execute simultaneously. | Serialization/locking ensures either cancellation wins (offers invalidated, no capacity retained) or valid pre-pickup state determines final outcome cleanly. | Never leave an active rider capacity slot held on a `CANCELLED` order. | BR-04, BR-07, BR-08, BR-15, BR-18 | Exact cutover rule when `PICKED_UP` races with cancellation. |
| EC-11 | Rider stops sending location updates | Online rider sends no location heartbeat for >= 60 seconds. | Mark rider offline (`BR-10`); exclude from new offers (`BR-11`); if assigned, monitor without creating a duplicate assignment (`AS-08`). | Stale riders receive no new offers; active assignment remains singular. | BR-10, BR-11, BR-07, AS-08 | Threshold duration before admin intervention on an offline assigned rider. |
| EC-12 | Dispatch worker crashes | Asynchronous dispatch worker fails mid-processing after order becomes `READY`. | Message visibility timeout / retry re-queues dispatch safely; idempotent state checks prevent duplicate offers or assignments. | `READY` orders are not permanently stranded; no duplicate active assignment. | BR-05, BR-06, BR-07 | Dead-letter handling policy after repeated worker failures. |
| EC-13 | Customer tracking connection is interrupted | Network drop interrupts customer live tracking stream/polling. | Customer reconnects with authorization check (`BR-16`) and receives current location and recalculated ETA immediately. | Tracking remains strictly authorized and recovers from transient disconnects. | BR-16, BR-04 | Transport protocol (WebSocket/SSE/polling) per API contract. |
| EC-14 | AI provider becomes unavailable | External LLM/AI service times out or returns errors during customer support query. | Degrade gracefully using deterministic order-status summary from backend records or safe fallback message without fabricating data. | Support never hallucinates order state. | BR-17 | Required fallback response schema per API contract. |
| EC-15 | All riders reach capacity while orders remain pending | All online riders are at full capacity during peak demand while `READY` orders wait. | Hold `READY` orders in retryable dispatch queue with backoff until capacity frees upon `DELIVERED` or `CANCELLED`. | Rider capacity is never exceeded; no assignment until capacity is released. | BR-05, BR-08, BR-15, AS-02, AS-06 | Customer delay notification or SLA cancellation threshold. |

## 11. Success Criteria

The following are **target acceptance criteria** that the completed Tomato Live system must satisfy in later implementation and validation phases (not claims of current completion):

- **Zero duplicate active rider assignments:** Every order has at most 1 active assignment under concurrent acceptance load.
- **Zero rider capacity violations:** Active assignments per rider never exceed configured rider capacity (`AS-02`).
- **Zero duplicate orders for equivalent idempotent requests:** Retrying order creation with the same idempotency key never creates extra orders.
- **Zero accepted forged payment events:** Invalid, unauthenticated, or duplicate payment webhooks never advance unpaid orders.
- **Zero accepted expired offers:** Any acceptance received after the 30-second TTL is rejected.
- **Successful asynchronous dispatch:** `READY` orders transition into queue-driven rider matching without blocking restaurant status updates.
- **Working real-time tracking:** 5-second rider updates, 60-second offline detection, and authorized customer-only order tracking operate reliably.
- **Updated delivery ETA:** Active delivery ETAs recalculate dynamically as rider coordinates update.
- **Grounded AI support responses:** AI support answers reflect verified live backend order state and handle provider failures without hallucination.
- **Evaluation workload readiness:** System sustains 100 riders and 300 orders within two minutes without invariant violations.
- **Deployed API availability:** All mandatory evaluation APIs and OpenAPI documentation at `/docs` are live and reachable on the deployed application.

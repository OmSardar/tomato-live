# Tomato Live — Use Case Catalogue

## 1. UML Use Case Diagram

![Tomato Live Use Case Diagram](../../diagrams/business/02-use-case-diagram.svg)

> [!NOTE]
> The editable native Draw.io source is located at [02-use-case-diagram.drawio](../../diagrams/business/02-use-case-diagram.drawio). Because no headless Draw.io CLI executable is installed in this environment, `diagrams/business/02-use-case-diagram.svg` has **not yet been exported** and requires manual export from VS Code Draw.io Integration (`File -> Export as -> SVG...`).

### UML Relationship & Semantic Review Notes

- **`«include»` Relationships:** All 8 `«include»` arrows point from the base/calling use case toward the included supporting use case (`Accept Paid Order` → `Validate Payment`, `Mark Food Ready` → `Initiate Dispatch`, `Accept Delivery Offer` → `Validate Offer` & `Validate Rider Capacity`, `Process Payment Notification` → `Verify Payment Signature`, `Ask AI Support` → `Retrieve Authorized Order Data` & `Generate Grounded Support Answer`, `View Estimated Arrival Time` → `Calculate ETA`). `Initiate Dispatch` models scheduling asynchronous background dispatch work rather than blocking the restaurant's request.
- **`«extend»` Semantic Review (`UC-30` → `UC-06`, `UC-05` → `UC-04`):**
  1. `Classify Delivery Delay` `--«extend»-->` `Ask AI Support` (`[Customer asks about a delay]`): Strictly valid conditional extension of `Ask AI Support`.
  2. `View Estimated Arrival Time` (`UC-05`) `--«extend»-->` `Track Delivery` (`UC-04`) (`[Sufficient location information exists]`): Note that `UC-05` is modeled both with a direct `Customer` association and as an `«extend»` of `UC-04`. In strict UML 2.x, if ETA is purely an optional enrichment inside live tracking, `UC-05` would omit the direct actor line; retaining both is valid only when `UC-05` is also invocable independently (e.g., as a standalone ETA view/endpoint) while conditionally enriching `Track Delivery`.

---

## 2. Use Case Index (`UC-01` – `UC-30`)

| ID | Use Case | Category | Primary Actor | Related FRs |
|---|---|---|---|---|
| UC-01 | Place Order | Customer Operations | Customer | FR-009–014 |
| UC-02 | View Order | Customer Operations | Customer | FR-005, FR-016 |
| UC-03 | Cancel Order | Customer Operations | Customer | FR-024, FR-025 |
| UC-04 | Track Delivery | Customer Operations | Customer | FR-068–071, FR-075, FR-076 |
| UC-05 | View Estimated Arrival Time | Customer Operations | Customer | FR-072–075 |
| UC-06 | Ask AI Support | Customer Operations | Customer | FR-077–085 |
| UC-07 | View Restaurant Orders | Restaurant Operations | Restaurant | FR-006, FR-017 |
| UC-08 | Accept Paid Order | Restaurant Operations | Restaurant | FR-018, FR-019 |
| UC-09 | Mark Food Ready | Restaurant Operations | Restaurant | FR-020, FR-047 |
| UC-10 | Cancel Restaurant Order | Restaurant Operations | Restaurant | FR-024, FR-025, FR-065, FR-067 |
| UC-11 | Update Location | Rider Operations | Rider | FR-038–043 |
| UC-12 | View Delivery Offers | Rider Operations | Rider | FR-007, FR-054 |
| UC-13 | Accept Delivery Offer | Rider Operations | Rider | FR-055–060 |
| UC-14 | Mark Order Picked Up | Rider Operations | Rider | FR-021 |
| UC-15 | Mark Order Delivered | Rider Operations | Rider | FR-022, FR-066, FR-076 |
| UC-16 | Monitor Orders | Administrative Operations | Admin | FR-008, FR-090 |
| UC-17 | Monitor Rider Availability | Administrative Operations | Admin | FR-042, FR-046, FR-091 |
| UC-18 | View Delay Classifications | Administrative Operations | Admin | FR-082, FR-083 |
| UC-19 | Manage Cancellations | Administrative Operations | Admin | FR-024, FR-025, FR-065, FR-067, FR-092 |
| UC-20 | Process Payment Notification | External Integrations | Payment Provider | FR-026–036 |
| UC-21 | Generate Evaluation Actors | External Integrations | Evaluation System | FR-087, FR-088 |
| UC-22 | Generate Grounded Support Answer | External Integrations | AI Provider | FR-080, FR-081, FR-084 |
| UC-23 | Verify Payment Signature | Supporting Behaviour | Tomato System *(via UC-20)* | FR-027–029 |
| UC-24 | Validate Payment | Supporting Behaviour | Tomato System *(via UC-08)* | FR-018, FR-019, FR-031, FR-032 |
| UC-25 | Initiate Dispatch | Supporting Behaviour | Tomato System *(via UC-09)* | FR-047–053 |
| UC-26 | Validate Offer | Supporting Behaviour | Tomato System *(via UC-13)* | FR-056–058, FR-061 |
| UC-27 | Validate Rider Capacity | Supporting Behaviour | Tomato System *(via UC-13)* | FR-044, FR-059 |
| UC-28 | Calculate ETA | Supporting Behaviour | Tomato System *(via UC-05)* | FR-072–074 |
| UC-29 | Retrieve Authorized Order Data | Supporting Behaviour | Tomato System *(via UC-06)* | FR-078, FR-079 |
| UC-30 | Classify Delivery Delay | Supporting Behaviour | Tomato System *(ext. UC-06)* | FR-082, FR-083 |

---

## 3. Customer Operations (`UC-01`–`UC-06`)

### UC-01: Place Order *(Critical)*
- **Primary Actor:** Customer
- **Preconditions:** Customer holds a valid `CUSTOMER` JWT; target restaurant exists.
- **Trigger:** Customer submits an order request with restaurant ID, items, delivery coordinates, and an idempotency key.
- **Main Success Scenario:**
  1. System authenticates caller and derives customer identity from JWT.
  2. System checks idempotency key scoped to this customer.
  3. System validates restaurant existence, item validity, and delivery coordinates.
  4. System persists the order in `PLACED` status with unpaid payment state and returns the created order.
- **Alternative / Failure Scenarios:**
  - *A1 (Duplicate Idempotency Key, Same Payload):* System returns the existing order without creating a duplicate (`FR-012`).
  - *A2 (Duplicate Idempotency Key, Different Payload):* System rejects with conflict error (`FR-013`).
  - *A3 (Invalid Restaurant/Coordinates):* System rejects with validation error.
- **Postconditions:** Order exists in `PLACED` unpaid state (or original order returned idempotently).
- **Related FRs:** `FR-001`, `FR-005`, `FR-009`–`FR-014`

### UC-02: View Order
- **Primary Actor:** Customer
- **Preconditions:** Customer holds valid JWT and owns the target order (or lists own orders).
- **Trigger:** Customer requests order details or order history.
- **Main Success Scenario:** System verifies `order.customer_id == caller_id` and returns current order status, payment status, and summary.
- **Alternative / Failure Scenarios:** Cross-customer order access is rejected (`FR-005`).
- **Postconditions:** Read-only; no state mutated.
- **Related FRs:** `FR-005`, `FR-016`

### UC-03: Cancel Order *(Proposed Policy)*
- **Primary Actor:** Customer
- **Preconditions:** Customer owns the order; order is in `PLACED` state *(Proposed)*.
- **Trigger:** Customer submits a cancellation request.
- **Main Success Scenario:**
  1. System verifies ownership and checks that order status is `PLACED`.
  2. System transitions order to `CANCELLED`, blocks future dispatch, and ends any pending lifecycle steps.
- **Alternative / Failure Scenarios:**
  - *A1 (Order already `ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, or `CANCELLED`):* System rejects customer cancellation (`FR-024`, `FR-025`).
  - *Unresolved:* Refund handling if payment had already completed while `PLACED` (`FR-037`).
- **Postconditions:** Order status is `CANCELLED`.
- **Related FRs:** `FR-005`, `FR-024`, `FR-025`, `FR-037`

### UC-04: Track Delivery *(Critical)*
- **Primary Actor:** Customer
- **Preconditions:** Customer owns the order; an active rider assignment exists; order is not `DELIVERED` or `CANCELLED`.
- **Trigger:** Customer connects to or polls the live tracking endpoint for their order.
- **Main Success Scenario:**
  1. System verifies order ownership (`BR-16`).
  2. System checks that an active rider assignment exists.
  3. System streams or returns the assigned rider's latest coordinates, order status, and—via `«extend»` (`UC-05`) when sufficient location data exists—updated ETA.
  4. Upon order transition to `DELIVERED` or `CANCELLED`, system terminates tracking updates.
- **Alternative / Failure Scenarios:**
  - *A1 (Unauthorized Customer):* Denied immediately (`FR-069`).
  - *A2 (No Rider Assigned Yet):* Tracking hides rider coordinates until assignment (`FR-070`).
  - *A3 (Connection Interrupted):* Client reconnects and receives latest state (`NFR-016`).
- **Postconditions:** Customer receives authorized live progress until terminal state.
- **Related FRs:** `FR-005`, `FR-068`–`FR-071`, `FR-075`, `FR-076`

### UC-05: View Estimated Arrival Time *(Critical)*
- **Primary Actor:** Customer *(also extends `UC-04`)*
- **Preconditions:** Customer owns the order; active rider assignment and fresh location coordinates exist.
- **Trigger:** Customer queries ETA or `UC-04` extends with ETA update.
- **Main Success Scenario:**
  1. System includes `UC-28` (`Calculate ETA`) using rider position, restaurant pickup (if pre-pickup), and customer coordinates.
  2. System returns current estimated arrival time.
- **Alternative / Failure Scenarios:** If location data is insufficient/stale, system omits/flags unavailable ETA rather than fabricating values.
- **Postconditions:** Current ETA returned.
- **Related FRs:** `FR-069`, `FR-072`–`FR-075`

### UC-06: Ask AI Support *(Critical)*
- **Primary Actor:** Customer
- **Preconditions:** Customer holds valid `CUSTOMER` JWT and owns the referenced order.
- **Trigger:** Customer submits a natural-language question regarding an order.
- **Main Success Scenario:**
  1. System includes `UC-29` (`Retrieve Authorized Order Data`) to verify ownership and fetch real status, timestamps, payment, and ETA.
  2. If the customer asks about a delay, `UC-30` (`Classify Delivery Delay`) extends `UC-06` to supply stage delay classification.
  3. System includes `UC-22` (`Generate Grounded Support Answer`) to produce a factual response grounded solely in verified data.
- **Alternative / Failure Scenarios:**
  - *A1 (Order Owned by Another Customer):* Rejected with forbidden error (`FR-078`).
  - *A2 (AI Provider Unavailable):* System degrades gracefully with a deterministic factual order summary (`FR-084`).
- **Postconditions:** Grounded answer returned and request logged.
- **Related FRs:** `FR-077`–`FR-086`

---

## 4. Restaurant Operations (`UC-07`–`UC-10`)

### UC-07: View Restaurant Orders
- **Primary Actor:** Restaurant
- **Preconditions:** Caller holds valid `RESTAURANT` JWT.
- **Trigger:** Restaurant requests incoming/active orders.
- **Main Success Scenario:** System scopes results strictly to `order.restaurant_id == caller.restaurant_id`.
- **Alternative / Failure Scenarios:** Cross-restaurant order lookup is rejected (`FR-006`).
- **Postconditions:** Restaurant order list returned.
- **Related FRs:** `FR-006`, `FR-017`

### UC-08: Accept Paid Order *(Critical)*
- **Primary Actor:** Restaurant
- **Preconditions:** Caller owns the target restaurant; order is in `PLACED` status.
- **Trigger:** Restaurant submits acceptance for an order.
- **Main Success Scenario:**
  1. System verifies restaurant ownership.
  2. System includes `UC-24` (`Validate Payment`) to confirm payment is verified.
  3. System transitions order status from `PLACED` to `ACCEPTED`.
- **Alternative / Failure Scenarios:**
  - *A1 (Order Unpaid):* Rejected (`FR-019`, `BR-03`).
  - *A2 (Order Not `PLACED`):* Rejected as illegal transition (`FR-023`).
- **Postconditions:** Order status is `ACCEPTED`.
- **Related FRs:** `FR-006`, `FR-018`, `FR-019`, `FR-023`

### UC-09: Mark Food Ready *(Critical)*
- **Primary Actor:** Restaurant
- **Preconditions:** Caller owns the restaurant; order is in `ACCEPTED` status.
- **Trigger:** Restaurant marks food preparation complete.
- **Main Success Scenario:**
  1. System verifies ownership and legal state (`ACCEPTED`).
  2. System transitions order status to `READY`.
  3. System includes `UC-25` (`Initiate Dispatch`) to enqueue an asynchronous dispatch job without blocking the HTTP response.
- **Alternative / Failure Scenarios:** Order not in `ACCEPTED` state is rejected (`FR-023`).
- **Postconditions:** Order is `READY` and asynchronous dispatch is queued.
- **Related FRs:** `FR-006`, `FR-020`, `FR-047`, `FR-048`

### UC-10: Cancel Restaurant Order *(Proposed Policy)*
- **Primary Actor:** Restaurant
- **Preconditions:** Caller owns the restaurant; order is pre-pickup (`PLACED`, `ACCEPTED`, or `READY`) *(Proposed)*.
- **Trigger:** Restaurant initiates cancellation.
- **Main Success Scenario:**
  1. System verifies ownership and pre-pickup status.
  2. System invalidates pending offers, releases assigned rider capacity once if assigned, blocks further dispatch, and sets status to `CANCELLED`.
- **Alternative / Failure Scenarios:** Post-pickup (`PICKED_UP` / `DELIVERED`) cancellation is rejected (`FR-025`). Refund policy unresolved (`FR-037`).
- **Postconditions:** Order status is `CANCELLED`.
- **Related FRs:** `FR-006`, `FR-024`, `FR-025`, `FR-065`, `FR-067`

---

## 5. Rider Operations (`UC-11`–`UC-15`)

### UC-11: Update Location *(Critical)*
- **Primary Actor:** Rider
- **Preconditions:** Caller holds valid `RIDER` JWT.
- **Trigger:** Rider client sends coordinate heartbeat every 5 seconds while online.
- **Main Success Scenario:**
  1. System verifies `RIDER` role and binds update to caller's `rider_id`.
  2. System validates coordinate bounds (`FR-039`), persists latest location + heartbeat timestamp, and marks rider `ONLINE`.
  3. Independently, if rider has active assignments, tracking recalculates ETA (`UC-28`) and notifies authorized customers (`FR-074`, `FR-075`).
- **Alternative / Failure Scenarios:** Invalid coordinates rejected (`FR-039`).
- **Postconditions:** Rider location and freshness updated.
- **Related FRs:** `FR-007`, `FR-038`–`FR-043`, `FR-074`, `FR-075`

### UC-12: View Delivery Offers
- **Primary Actor:** Rider
- **Preconditions:** Caller holds valid `RIDER` JWT.
- **Trigger:** Rider requests active delivery offers.
- **Main Success Scenario:** System returns `PENDING`, unexpired offers targeted exclusively at `caller.rider_id`.
- **Alternative / Failure Scenarios:** Expired or other riders' offers are excluded (`FR-007`, `FR-054`).
- **Postconditions:** Read-only.
- **Related FRs:** `FR-007`, `FR-054`

### UC-13: Accept Delivery Offer *(Critical)*
- **Primary Actor:** Rider
- **Preconditions:** Caller holds valid `RIDER` JWT; `PENDING` offer exists for caller.
- **Trigger:** Rider accepts a delivery offer.
- **Main Success Scenario:**
  1. System includes `UC-26` (`Validate Offer`) to verify ownership, `PENDING` state, unexpired 30s TTL, and unassigned `READY` order state.
  2. System includes `UC-27` (`Validate Rider Capacity`) to atomically reserve one capacity slot (`active < max`).
  3. System commits the single active rider assignment, marks the offer accepted, and invalidates any other open offers for the order.
- **Alternative / Failure Scenarios:**
  - *A1 (Offer Expired `> 30s` or Already Closed):* Rejected (`FR-057`).
  - *A2 (Concurrent Acceptance by Another Rider):* Atomic check ensures first wins; second rejected (`FR-060`).
  - *A3 (Rider Capacity Full Under Concurrency):* Atomic reservation rejects second offer (`FR-059`).
- **Postconditions:** Order has exactly one active rider assignment and rider active count increments by 1.
- **Related FRs:** `FR-007`, `FR-055`–`FR-060`, `FR-065`

### UC-14: Mark Order Picked Up
- **Primary Actor:** Rider
- **Preconditions:** Caller is the actively assigned rider for the order; order is `READY`.
- **Trigger:** Rider confirms food pickup at the restaurant.
- **Main Success Scenario:** System verifies assignment ownership and transitions order from `READY` to `PICKED_UP`.
- **Alternative / Failure Scenarios:** Unassigned rider or illegal state transition is rejected (`FR-007`, `FR-023`).
- **Postconditions:** Order status is `PICKED_UP` (post-pickup cancellations now blocked).
- **Related FRs:** `FR-007`, `FR-021`, `FR-023`

### UC-15: Mark Order Delivered
- **Primary Actor:** Rider
- **Preconditions:** Caller is the actively assigned rider; order is `PICKED_UP`.
- **Trigger:** Rider confirms delivery completion at customer drop-off.
- **Main Success Scenario:**
  1. System verifies assignment ownership and transitions order from `PICKED_UP` to `DELIVERED`.
  2. System releases the rider's reserved capacity slot **exactly once** (`FR-066`) and terminates live order tracking (`FR-076`).
- **Alternative / Failure Scenarios:** Repeated completion requests do not double-release capacity (`BR-15`).
- **Postconditions:** Order is `DELIVERED`; rider capacity decremented once; tracking closed.
- **Related FRs:** `FR-007`, `FR-022`, `FR-066`, `FR-076`

---

## 6. Administrative Operations (`UC-16`–`UC-19`)

### UC-16: Monitor Orders
- **Primary Actor:** Admin
- **Preconditions:** Caller holds valid `ADMIN` JWT.
- **Trigger:** Admin queries platform orders and statuses.
- **Main Success Scenario:** System returns filtered order states, assignment status, and timestamps across orders.
- **Alternative / Failure Scenarios:** Non-admin callers rejected (`FR-004`).
- **Postconditions:** Read-only.
- **Related FRs:** `FR-008`, `FR-090`

### UC-17: Monitor Rider Availability
- **Primary Actor:** Admin
- **Preconditions:** Caller holds valid `ADMIN` JWT.
- **Trigger:** Admin views rider fleet availability.
- **Main Success Scenario:** System returns each rider's `ONLINE`/`OFFLINE` state, last heartbeat age (`< 60s` freshness), and capacity load.
- **Alternative / Failure Scenarios:** Non-admin callers rejected (`FR-004`).
- **Postconditions:** Read-only.
- **Related FRs:** `FR-008`, `FR-042`, `FR-046`, `FR-091`

### UC-18: View Delay Classifications
- **Primary Actor:** Admin
- **Preconditions:** Caller holds valid `ADMIN` JWT.
- **Trigger:** Admin inspects late orders and delay stage classifications.
- **Main Success Scenario:** System displays categorized delay causes (restaurant prep, dispatch search, transit) computed from order timestamps.
- **Alternative / Failure Scenarios:** Non-admin callers rejected (`FR-004`).
- **Postconditions:** Read-only.
- **Related FRs:** `FR-008`, `FR-082`, `FR-083`

### UC-19: Manage Cancellations *(Proposed Policy)*
- **Primary Actor:** Admin
- **Preconditions:** Caller holds valid `ADMIN` JWT; order is pre-pickup.
- **Trigger:** Admin executes an operational cancellation.
- **Main Success Scenario:** System validates pre-pickup status, invalidates pending offers, releases assigned rider capacity once if assigned, blocks further dispatch, and sets status to `CANCELLED`.
- **Alternative / Failure Scenarios:** Post-pickup cancellation rejected (`FR-025`). Refund execution unresolved (`FR-037`).
- **Postconditions:** Order is `CANCELLED`.
- **Related FRs:** `FR-008`, `FR-024`, `FR-025`, `FR-065`, `FR-067`, `FR-092`

---

## 7. External Integrations (`UC-20`–`UC-22`)

### UC-20: Process Payment Notification *(Critical)*
- **Primary Actor:** Payment Provider
- **Preconditions:** Target order exists; webhook secret is configured.
- **Trigger:** Payment Provider sends HTTP `POST` to `/api/payments/webhook`.
- **Main Success Scenario:**
  1. System includes `UC-23` (`Verify Payment Signature`) to validate HMAC-SHA256 over the raw payload and replay protection metadata.
  2. System checks idempotency of the event ID (`FR-030`).
  3. On payment success for a `PLACED` order, system confirms payment (`FR-031`), unlocking restaurant acceptance (`BR-03`).
- **Alternative / Failure Scenarios:**
  - *A1 (Invalid Signature):* Rejected immediately without state changes (`FR-028`).
  - *A2 (Duplicate Event Replay):* Returns idempotent success without re-processing (`FR-030`).
  - *A3 (Payment Failed):* Keeps order unpaid (`FR-032`); awaits subsequent valid payment or cancellation.
  - *A4 (Order Already `CANCELLED`):* Logs late webhook for reconciliation without reviving order (`FR-035`).
- **Postconditions:** Payment state confirmed once or rejected/logged safely.
- **Related FRs:** `FR-026`–`FR-036`

### UC-21: Generate Evaluation Actors
- **Primary Actor:** Evaluation System
- **Preconditions:** Evaluation endpoint is explicitly enabled in environment configuration (`FR-088`).
- **Trigger:** Evaluation harness requests `/api/eval/actors`.
- **Main Success Scenario:** System provisions/returns test actors and auth credentials per evaluation contract.
- **Alternative / Failure Scenarios:** When evaluation flag is disabled, endpoint rejects access (`FR-088`, `NFR-030`).
- **Postconditions:** Evaluation test actors ready for automated harness.
- **Related FRs:** `FR-087`, `FR-088`

### UC-22: Generate Grounded Support Answer *(Critical)*
- **Primary Actor:** AI Provider *(invoked via `«include»` from `UC-06`)*
- **Preconditions:** Authorized order facts have been retrieved via `UC-29`.
- **Trigger:** `UC-06` forwards sanitized customer question and authoritative backend order context.
- **Main Success Scenario:** AI Provider synthesizes a clear response constrained strictly to the supplied backend order facts.
- **Alternative / Failure Scenarios:** Timeout or provider error triggers deterministic backend factual fallback (`FR-084`).
- **Postconditions:** Grounded natural-language answer returned to `UC-06`.
- **Related FRs:** `FR-080`, `FR-081`, `FR-084`, `FR-085`

---

## 8. Supporting System Behaviour (`UC-23`–`UC-30`)

### UC-23: Verify Payment Signature
- **Invoked By:** `UC-20` (`«include»`)
- **Behaviour:** Computes HMAC-SHA256 over the raw webhook request body with the configured shared secret, performs constant-time signature comparison, and verifies replay/freshness metadata (`FR-027`–`FR-029`).

### UC-24: Validate Payment
- **Invoked By:** `UC-08` (`«include»`)
- **Behaviour:** Verifies that the target order has a confirmed payment record prior to permitting restaurant transition from `PLACED` to `ACCEPTED` (`FR-018`, `FR-019`, `BR-03`).

### UC-25: Initiate Dispatch *(Critical)*
- **Invoked By:** `UC-09` (`«include»`)
- **Behaviour:** Schedules asynchronous background dispatch upon `READY` transition without blocking the restaurant HTTP thread (`FR-047`). Background workers verify eligibility (`READY`, unassigned, uncancelled), select the nearest `ONLINE` rider (`< 60s` heartbeat, capacity `> 0`, within search radius), issue a 30-second offer, handle backoff retries if no rider is available, and recover safely on worker failure (`FR-048`–`FR-053`, `FR-061`–`FR-064`).

### UC-26: Validate Offer *(Critical)*
- **Invoked By:** `UC-13` (`«include»`)
- **Behaviour:** Atomically verifies that the offer is owned by the accepting rider, is in `PENDING` state, has not exceeded its 30-second expiration timestamp, and references an unassigned, uncancelled `READY` order (`FR-056`–`FR-058`, `FR-060`).

### UC-27: Validate Rider Capacity *(Critical)*
- **Invoked By:** `UC-13` (`«include»`)
- **Behaviour:** Atomically verifies `active_assignments < max_capacity` and reserves one capacity slot inside the assignment transaction so concurrent acceptances never exceed rider capacity (`FR-044`, `FR-059`, `BR-08`).

### UC-28: Calculate ETA *(Critical)*
- **Invoked By:** `UC-05` (`«include»`) and triggered on live rider location updates (`UC-11`)
- **Behaviour:** Computes dynamic ETA using route-leg geographic distance (rider → restaurant → customer before pickup; rider → customer after pickup) and configurable average speed when fresh location data is available (`FR-072`–`FR-074`, `AS-09`).

### UC-29: Retrieve Authorized Order Data
- **Invoked By:** `UC-06` (`«include»`)
- **Behaviour:** Verifies customer ownership of the queried order (`FR-078`) and reads authoritative order status, payment status, assignment status, timestamps, and ETA from backend storage (`FR-079`).

### UC-30: Classify Delivery Delay
- **Extends:** `UC-06` (`«extend»`, condition: customer asks about a delay)
- **Behaviour:** Evaluates stage-by-stage order timestamps (`PLACED` → `ACCEPTED` → `READY` → assignment → `PICKED_UP` → current time) to classify delay root cause for grounded customer explanations and admin monitoring (`FR-082`, `FR-083`).

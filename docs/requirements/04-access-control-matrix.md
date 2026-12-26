# Tomato Live — Role-Based Access Control Matrix

> [!NOTE]
> **Permission Legend:**
> - **Yes:** Permitted across resources within the endpoint's scope.
> - **Own:** Permitted **only** for resources owned by the authenticated actor (verified via subject/entity ownership, not just role claim).
> - **Assigned:** Permitted **only** for offers or orders actively assigned to the authenticated rider.
> - **No:** Explicitly denied (`403 Forbidden` when authenticated with another role, or `401 Unauthorized` when unauthenticated).

## 1. Resource-Level Permission Matrix

| Resource / Action | Customer | Restaurant | Rider | Admin | Related FR / BR |
|---|---|---|---|---|---|
| Create order (`POST /api/orders`) | **Yes** *(Own)* | **No** | **No** | **No** | FR-009, FR-011, BR-01 |
| View order details (`GET /api/orders/{id}`) | **Own** | **Own** *(Restaurant orders)* | **Assigned** | **Yes** | FR-005–008, FR-016, FR-017 |
| List orders (`GET /api/orders`) | **Own** | **Own** *(Restaurant orders)* | **Assigned** *(Active/offered)* | **Yes** | FR-005–008, FR-016, FR-017 |
| Cancel order (`PLACED` state) *(Proposed)* | **Own** | **Own** | **No** | **Yes** | FR-024, FR-092 |
| Cancel order (`ACCEPTED` / `READY`, pre-pickup) *(Proposed)* | **No** | **Own** | **No** | **Yes** | FR-024, FR-092 |
| Cancel order (`PICKED_UP` / `DELIVERED` / `CANCELLED`) | **No** | **No** | **No** | **No** | FR-025 |
| Accept paid order (`PLACED` → `ACCEPTED`) | **No** | **Own** *(If paid)* | **No** | **No** | FR-018, FR-019, BR-03 |
| Mark food ready (`ACCEPTED` → `READY`) | **No** | **Own** | **No** | **No** | FR-020, BR-05 |
| Update rider location (`latitude`, `longitude`) | **No** | **No** | **Own** | **No** | FR-007, FR-038 |
| View delivery offers | **No** | **No** | **Assigned** *(Targeted rider)* | **Yes** | FR-007, FR-054 |
| Accept / reject delivery offer | **No** | **No** | **Assigned** *(Targeted rider)* | **No** | FR-007, FR-055, FR-056 |
| Mark order picked up (`READY` → `PICKED_UP`) | **No** | **No** | **Assigned** | **No** | FR-021 |
| Mark order delivered (`PICKED_UP` → `DELIVERED`) | **No** | **No** | **Assigned** | **No** | FR-022 |
| Live order tracking & ETA (`GET /api/orders/{id}/track`) | **Own** *(Post-assignment)* | **No** *(or Own — verify brief)* | **Assigned** *(Optional)* | **Yes** *(Monitor)* | FR-068–076, BR-16 |
| Ask AI customer support (`POST /api/support/ask`) | **Own** | **No** | **No** | **No** *(or Admin audit)* | FR-077–081, BR-17 |
| Monitor orders, rider availability & delay classifications | **No** | **No** | **No** | **Yes** | FR-046, FR-083, FR-090, FR-091 |

---

## 2. Special Endpoint Authorization

| Endpoint | Authentication Mechanism | Authorization & Security Controls | Related FR / NFR |
|---|---|---|---|
| `/api/eval/actors` | **Environment-Controlled** | Disabled by default when evaluation mode flag is off (`FR-088`, `NFR-030`). When enabled for evaluation, gated by configured evaluation toggle/header/admin rule per evaluation contract. Never active in unrestricted production mode. | FR-087, FR-088, NFR-030 |
| `/api/payments/webhook` | **HMAC-SHA256 Signature** *(No User JWT)* | Caller is external Payment Provider. Must pass cryptographic HMAC-SHA256 verification over the raw request body plus replay protection (`FR-027`–`FR-029`). Invalid/missing signatures are rejected immediately without state mutation. | FR-026–030, NFR-029 |
| `/docs` | **Public / Read-Only OpenAPI** | Serves OpenAPI 3 documentation and schema explorer as required by `ENG` (`FR-089`, `NFR-034`). Must not expose live credentials, secrets, or unauthenticated state-mutating operations. | FR-089, NFR-034 |
| `/api/orders` | **Bearer JWT** | `POST`: restricted to `CUSTOMER`; customer identity derived from verified JWT subject (`FR-009`, `FR-011`), never trusted from arbitrary client body fields; idempotency key scoped per customer. `GET`: filtered strictly by caller role and ownership (`Own` / `Assigned` / `Admin`). | FR-005–009, FR-011, FR-016 |
| `/api/orders/{id}/track` | **Bearer JWT** | Restricted to `CUSTOMER` owning order `{id}` (or `ADMIN` monitoring). Returns rider coordinates and ETA **only after** a rider assignment exists (`FR-070`), and terminates tracking upon `DELIVERED` or `CANCELLED` (`FR-076`). | FR-068–076, BR-16, NFR-028 |
| `/api/support/ask` | **Bearer JWT** | Restricted to authenticated `CUSTOMER`. System verifies caller owns referenced order `{orderId}` (`FR-078`) before retrieving backend order state (`FR-079`) and calling AI provider (`FR-080`). Cross-customer order queries are rejected. | FR-077–085, BR-16, BR-17, NFR-028 |

---

## 3. Order State Transition Permission Matrix

| Current State | Target State | Allowed Roles | Mandatory Preconditions | Forbidden Roles / Notes |
|---|---|---|---|---|
| *(New)* | `PLACED` | `Customer` | Valid restaurant, valid items, delivery coordinates, unique customer-scoped idempotency key (`FR-009`–`FR-014`). | `Restaurant`, `Rider`, `Admin` |
| `PLACED` | `ACCEPTED` | `Restaurant` (`Own`) | Payment status must be **Confirmed** (`BR-03`, `FR-018`). Unpaid acceptance is rejected (`FR-019`). | `Customer`, `Rider`, `Admin` |
| `ACCEPTED` | `READY` | `Restaurant` (`Own`) | Order currently in `ACCEPTED` (`FR-020`). Triggers async dispatch (`FR-047`). | `Customer`, `Rider`, `Admin` |
| `READY` | `PICKED_UP` | `Rider` (`Assigned`) | Active rider assignment exists for caller (`FR-021`). | `Customer`, `Restaurant`, `Admin`, unassigned `Rider` |
| `PICKED_UP` | `DELIVERED` | `Rider` (`Assigned`) | Caller is assigned rider (`FR-022`). Releases rider capacity **exactly once** (`FR-066`) and ends tracking (`FR-076`). | `Customer`, `Restaurant`, `Admin`, unassigned `Rider` |
| `PLACED` | `CANCELLED` | `Customer` (`Own`) *(Proposed)*, `Restaurant` (`Own`) *(Proposed)*, `Admin` *(Proposed)* | Valid authorization and pre-pickup state (`FR-024`). | `Rider` |
| `ACCEPTED` / `READY` | `CANCELLED` | `Restaurant` (`Own`) *(Proposed)*, `Admin` *(Proposed)* | Pre-pickup state (`FR-024`). Invalidates open offers (`FR-065`), releases assigned rider capacity once if assigned (`FR-067`), blocks dispatch (`BR-18`). | `Customer` *(Proposed)*, `Rider` |
| `PICKED_UP` / `DELIVERED` / `CANCELLED` | `CANCELLED` | **None** | Terminal or post-pickup cancellation is rejected (`FR-025`). | All roles (`Customer`, `Restaurant`, `Rider`, `Admin`) |

---

## 4. Resource Ownership & BOLA Prevention Rules

A valid JWT signature and matching role claim are **necessary but insufficient** for authorization. Every endpoint operating on an identifiable domain entity shall enforce object-level ownership (`NFR-028`):

1. **Customer Ownership (`FR-005`, `FR-069`, `FR-078`):** `order.customer_id` must equal the authenticated JWT `subject` (customer ID). Customers cannot query, track, cancel, or ask AI support about another customer's order ID—even when guessing sequential or UUID identifiers.
2. **Restaurant Ownership (`FR-006`):** `order.restaurant_id` must match the authenticated restaurant principal's owned restaurant ID. Restaurant A cannot view, accept, mark ready, or cancel orders placed with Restaurant B.
3. **Rider Ownership & Assignment (`FR-007`):**
   - Location updates apply strictly to the authenticated rider's own `rider_id` (derived from JWT, not forged in request payload).
   - Offer retrieval and offer acceptance require `offer.rider_id == authenticated_rider_id`.
   - Pickup and delivery state transitions require an active assignment where `assignment.rider_id == authenticated_rider_id`.
4. **Live Tracking Privacy (`FR-070`, `BR-16`):** Customers receive location updates only for the rider actively assigned to their own order, never for arbitrary rider IDs or unassigned riders.

---

## 5. Proposed Cancellation Policies vs. Confirmed Competition Rules

| Aspect | Classification | Policy Definition |
|---|---|---|
| Order state machine & preventing dispatch of cancelled orders (`BR-04`, `BR-18`) | **Confirmed** | Cancelled orders must never transition back to active states or receive new rider assignments. |
| Release rider capacity once on cancellation if assigned (`FR-067`, `BR-15` principle) | **Proposed / Derived** | Prevents permanent capacity leaks if an order is cancelled after assignment and before pickup. |
| Customer cancellation permitted only while `PLACED` (`FR-024`) | **Proposed Initial Policy** | Protects restaurants from sunk preparation costs once `ACCEPTED` *(verify against competition brief)*. |
| Restaurant & Admin cancellation permitted before `PICKED_UP` (`FR-024`) | **Proposed Initial Policy** | Allows operational recovery prior to food handoff *(verify against competition brief)*. |
| Cancellation rejected at/after `PICKED_UP` (`FR-025`) | **Proposed Initial Policy** | Once food is with the rider, cancellation is disallowed in the standard workflow. |
| Refund execution / refund provider integration (`FR-037`) | **Unresolved** | **Do not invent a refund provider or automated refund workflow.** Refund policy (full/partial/manual) must be confirmed from the competition brief or API contract before implementation. |

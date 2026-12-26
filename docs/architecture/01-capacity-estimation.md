# Tomato Live — Capacity Estimation and Load Analysis

> [!NOTE]
> **Classification & Evidence Policy:** This document establishes preliminary, mathematically justified capacity estimates for Tomato Live prior to Phase 04 architecture and database design. **No application code, load tests, or benchmarks have been executed.** Every figure is explicitly tagged as one of:
> - **Competition Requirement / Brief Value** — stated in the project brief (flagged *Needs Brief Verification* where no standalone competition document exists in the repository).
> - **Engineering Assumption** — preliminary modelling input chosen for estimation.
> - **Derived Estimate** — value computed mathematically from given inputs and assumptions.
> - **Proposed Target** — engineering design or load-testing target (not a proven limit).
> - **Measured Result** — *None yet* (reserved for future Phase 08+ benchmarking).

---

## 1. Introduction

This analysis estimates expected throughput, asynchronous dispatch concurrency, rider capacity constraints, relational storage growth, in-memory state size, real-time tracking connections, network payload bandwidth, database connection pooling, and initial deployment sizing for **Tomato Live**—a city-scale real-time food delivery backend targeting approximately **50,000 orders per day**.

**Unit Conventions (Decimal SI Standard):**

Unless explicitly annotated with binary IEC notation (`KiB`, `MiB`, `GiB`, `TiB`), all storage and bandwidth calculations use **decimal (SI) units** and distinguish **bits (`b`)** from **bytes (`B`)**:

- `1 KB = 1,000 B`, `1 MB = 1,000,000 B` ($10^6$ B), `1 GB = 1,000,000,000 B` ($10^9$ B), `1 TB = 10^{12}` B.
- `1 B = 8 bits`.
- `1 Kbps = 1,000 bps`, `1 Mbps = 1,000,000 bps`.
- Unrounded intermediate values are retained during calculations; only reported outputs are rounded. Binary equivalents are noted alongside major totals for operational tooling comparison (e.g., cloud disks and OS memory reporting often use GiB/TiB).

**Cross-Document Audit Findings:**

1. **Authoritative Source Gap:** As noted in Phase 01–02, no standalone competition problem-statement file is currently stored in this repository; competition workload parameters below are carried forward from the Phase 01–03 brief and marked *Needs Brief Verification* where appropriate.
2. **Evaluation vs. Simulator Workload Discrepancy:** Phase 02 [`FR-097`](../requirements/02-functional-requirements.md) and [`NFR-040`](../requirements/03-non-functional-requirements.md) describe the `G2` simulator using `300 orders` in `120 s` (matching the evaluation workload), whereas the Phase 03 brief distinguishes **evaluation workload (`300 orders`, `100 riders`, `120 s`)** from **simulator workload (`200 orders`, `100 riders`)**. Both are kept strictly separate here; Phase 02 docs were **not** silently edited and this difference is logged as an open confirmation item.
3. **Technology Choices Not Yet Finalized:** Relational database figures use PostgreSQL as an illustrative candidate measurement target, in-memory figures use Redis / Redis Streams as illustrative modelling baselines, and real-time tracking uses Server-Sent Events (SSE) as an illustrative assumption. Final technology selections and API transport contracts belong to Phase 04+.

---

## 2. Given Requirements

These parameters come from the project brief and Phase 01–02 specifications. No standalone competition PDF/Markdown brief is present in the repo, so exact evaluation values remain subject to final verification against the original brief.

| Parameter | Value | Source / Verification Status |
|---|---:|---|
| Daily orders (city-scale context) | `50,000` | Brief / Phase 01–02 (`NFR-008`) |
| Evaluation orders | `300` | Evaluation brief (`NFR-009`; *Needs Brief Verification*) |
| Evaluation riders | `100` | Evaluation brief (`NFR-010`; *Needs Brief Verification*) |
| Evaluation duration | `120 seconds` | Evaluation brief (`NFR-009`; *Needs Brief Verification*) |
| Rider location update interval | `5 seconds` | Confirmed (`BR-10` context, `NFR-007`) |
| Rider offline threshold | `60 seconds` | Confirmed (`BR-10`, `NFR-006`) |
| Delivery offer expiration | `30 seconds` | Confirmed (`BR-09`, `NFR-005`) |
| Example rider capacity | `2` | Phase 01 assumption (`AS-02`) / Phase 03 example |
| Simulator orders | `200` | Phase 03 brief (*distinct from 300 evaluation orders; verify against `FR-097`/`NFR-040`*) |
| Simulator riders | `100` | Phase 03 brief |

> [!IMPORTANT]
> **Evaluation vs. Simulator Separation:** Never conflate the **evaluation workload** (`300 orders`, `100 riders`, `120 s` → `2.5 orders/s` average) with the **simulator workload** (`200 orders`, `100 riders` → `1.67 orders/s` if spread over `120 s`, or `80 s` at `2.5 orders/s`). Evaluation numbers govern competition sizing and testing targets.

---

## 3. Estimation Assumptions

The parameters below are **preliminary modelling assumptions**, not confirmed competition mandates or measured production telemetry.

| Parameter | Assumption | Notes / Rationale |
|---|---:|---|
| Peak traffic multiplier | `10×` | Models dinner/lunch meal-hour surge relative to 24-hour average |
| Concurrent city peak riders | `10,000` | Conservative upper-bound active fleet during city peak (*not* assumed equal to unique daily riders) |
| Average order lifecycle | `30 minutes` (`1,800 s`) | Placement through final delivery completion |
| Average tracking subscription | `20 minutes` (`1,200 s`) | Active tracking window post-assignment until delivery |
| Customers using live tracking | `80%` | Fraction of orders opening a live tracking stream |
| Average offers per order | `2` | Accounts for rejections/timeouts prior to acceptance |
| Rider offer polling interval | `5 seconds` | Conservative fallback assumption if riders poll instead of push |
| Customer order retrievals | `3 per order` | Status checks during preparation and delivery |
| Average items per order | `3` | Baseline line-item count for storage sizing |
| Order-related storage | `5 KB` (`5,000 B`) | Sum of order, items, payment, history, offers, assignment, idempotency, dispatch, and metadata rows |
| Location payload | `200 bytes` | JSON coordinates, timestamp, accuracy, metadata (body only) |
| SSE event payload | `300 bytes` | JSON location, ETA, status event payload (body only) |
| Redis location memory per rider | `500 bytes` | Key + geospatial/hash/metadata overhead estimate per rider |
| Customers using AI support | `10%` | Fraction of orders generating an AI support request |
| Capacity headroom | `30%` | Multiplier `1.30×` applied to estimated peak rates for safety margin |

*Additional section-specific assumptions:* 8-hour rider shift (Section 6), 100 ms dispatch processing time and 70% target worker utilization (Section 8), 40% relational database overhead for indexes/bloat/padding (Section 10), hypothetical 32 KB incremental memory per live connection (Section 12), 60% DB-using HTTP requests with 30 ms average holding time (Section 14).

*Sanity Check on Rider Assumption:* `10,000` concurrent peak riders working `8 hours/day` equates to `80,000 rider-hours/day`. Against `50,000 orders/day`, that implies only `0.625 orders/rider-hour` on average (and `20,833 / 10,000 ≈ 2.08 orders/rider-hour` at `10×` peak). Thus, `10,000` peak riders is intentionally a **conservative high-load stress assumption** for location, Redis, and network sizing.

---

## 4. Order Throughput

**1. Given Values:**

- Daily orders: $N_{\text{day}} = 50{,}000\text{ orders/day}$.
- Time conversions: $24\text{ h/day}$, $1{,}440\text{ min/day}$, $86{,}400\text{ s/day}$.

**2. Mathematical Formulas:**

$$\lambda_{\text{hour}} = \frac{N_{\text{day}}}{24}, \quad \lambda_{\text{min}} = \frac{N_{\text{day}}}{1{,}440}, \quad \lambda_{\text{sec}} = \frac{N_{\text{day}}}{86{,}400}, \quad \bar{T}_{\text{inter}} = \frac{86{,}400}{N_{\text{day}}}$$

**3. Substitution & 4. Calculated Results:**

- Orders per hour: $50{,}000 / 24 = 2{,}083.33\text{ orders/hour}$.
- Orders per minute: $50{,}000 / 1{,}440 = 34.72\text{ orders/minute}$.
- Orders per second: $50{,}000 / 86{,}400 = 0.578704 \approx \mathbf{0.5787\text{ orders/second}}$.
- Average inter-arrival interval: $86{,}400 / 50{,}000 = \mathbf{1.728\text{ seconds}}$ *(exact)*.

| Metric | Value | Classification |
|---|---:|---|
| Orders / day | `50,000` | Competition Scale Context |
| Orders / hour | `2,083.33` | Derived Estimate |
| Orders / minute | `34.72` | Derived Estimate |
| Orders / second | `0.5787` | Derived Estimate |
| Average interval between orders | `1.728 s` | Derived Estimate (exact) |

**5. Engineering Interpretation:**

Average order creation (`~0.58 RPS`) is modest and would not stress a modern backend on its own. However, order creation **does not represent the total system workload** because each order fans out into multiple lifecycle calls (payment webhook, restaurant updates, dispatch offers, pickup/delivery updates, customer reads, tracking, and AI support), and continuous rider location heartbeats plus offer polling dominate total HTTP volume (Section 7).

---

## 5. Peak Traffic Estimation

Food delivery demand clusters sharply around meal times (lunch and dinner). Peak order rates are modelled using multiplicative factors on the unrounded 24-hour average $\lambda_{\text{avg}} = 50{,}000 / 86{,}400 = 0.578704\text{ orders/s}$ with a `30%` headroom multiplier ($1.30\times$).

**Mathematical Formulas:**

$$\lambda_{\text{peak}}(m) = m \times \lambda_{\text{avg}}, \quad \lambda_{\text{headroom}}(m) = \lambda_{\text{peak}}(m) \times 1.30, \quad \lambda_{\text{eval}} = \frac{N_{\text{eval}}}{T_{\text{eval}}}$$

**Scenario Matrix:**

| Scenario | Multiplier | Orders / hour equiv. | Order RPS | With 30% Headroom | Classification |
|---|---:|---:|---:|---:|---|
| Average load | `1×` | `2,083.33` | `0.579` | `0.752` | Derived Estimate |
| Moderate load | `3×` | `6,250.00` | `1.736` | `2.257` | Derived Estimate |
| Busy load | `5×` | `10,416.67` | `2.894` | `3.762` | Derived Estimate |
| Estimated peak | `10×` | `20,833.33` | `5.787` | `7.523` | Derived Estimate |
| Heavy surge | `20×` | `41,666.67` | `11.574` | `15.046` | Stress Estimate |
| Extreme stress | `50×` | `104,166.67` | `28.935` | `37.616` | Extreme Stress |

**Evaluation Burst Calculation:**

1. **Given:** $N_{\text{eval}} = 300\text{ orders}$, $T_{\text{eval}} = 120\text{ s}$, headroom $= 30\%$.
2. **Formula & Substitution:** $\lambda_{\text{eval}} = 300 / 120 = 2.5\text{ RPS}$; $\lambda_{\text{eval, headroom}} = 2.5 \times 1.30 = 3.25\text{ RPS}$.
3. **Summary Table:**

| Metric | Value | Classification |
|---|---:|---|
| Average order RPS | `0.579` | Derived Estimate |
| Peak order RPS (`10×`) | `5.787` | Derived Estimate |
| Peak with 30% headroom | `7.523` | Derived Estimate |
| Rounded order creation target | **`8 RPS`** | Proposed Target (`ceil(7.523)`) |
| Evaluation order RPS | `2.5` | Derived from Evaluation Workload |
| Evaluation with 30% headroom | `3.25 RPS` | Derived Estimate |

**Engineering Interpretation — Average vs. Instantaneous Bursts:**

`300 orders` arriving within `120 seconds` yields an *average* of `2.5 orders/s`, **not** a guarantee of uniform spacing. Client scripts, restaurant menu openings, or flash promotions can send 30–100+ concurrent requests inside a single second. Therefore, order creation must remain safe under instantaneous concurrency bursts (e.g., idempotency unique constraints and bounded pools), not just smooth average arrivals.

---

## 6. Rider Location Throughput

**1. Given Values:**

- Update interval: $\Delta t = 5\text{ s/update}$.
- Evaluation riders: $R_{\text{eval}} = 100$ over $T_{\text{eval}} = 120\text{ s}$.
- Assumed peak concurrent city riders: $R_{\text{city}} = 10{,}000$.
- Shift assumption (for daily volume): $8\text{ hours/rider/day}$.

**2. Mathematical Formulas:**

$$u_{\text{min}} = \frac{60}{\Delta t}, \quad u_{\text{hour}} = \frac{3{,}600}{\Delta t}, \quad u_{\text{shift}} = 8 \times u_{\text{hour}}$$

$$\lambda_{\text{loc}} = \frac{R}{\Delta t}, \quad N_{\text{eval, loc}} = \lambda_{\text{loc, eval}} \times T_{\text{eval}}, \quad N_{\text{day, loc}} = R_{\text{city}} \times u_{\text{shift}}$$

**3. Substitution & 4. Calculated Results:**

- Per-rider rate: $60/5 = \mathbf{12\text{ updates/min}}$, $3{,}600/5 = \mathbf{720\text{ updates/hour}}$, $8 \times 720 = \mathbf{5{,}760\text{ updates/8-h shift}}$.
- Evaluation: $100 / 5 = \mathbf{20\text{ RPS}}$; total requests $= 20 \times 120 = \mathbf{2{,}400\text{ requests}}$.
- City peak: $10{,}000 / 5 = \mathbf{2{,}000\text{ RPS}}$.
- Daily city location updates: $10{,}000 \times 5{,}760 = \mathbf{57{,}600{,}000}$ (**57.6 million updates/day**).

| Metric | Value | Classification |
|---|---:|---|
| Updates / minute / rider | `12` | Derived Estimate |
| Updates / hour / rider | `720` | Derived Estimate |
| Updates / 8-hour shift / rider | `5,760` | Derived (8 h assumption) |
| Evaluation location RPS | `20` | Derived (`NFR-007`) |
| Evaluation location requests (`120 s`) | `2,400` | Derived Estimate |
| City peak location RPS | `2,000` | Derived (10,000 rider assumption) |
| Daily location updates (`10,000 × 8 h`) | `57.6 million` | Derived Estimate |

**Rider Population Scalability Table (at 5-second interval):**

| Concurrent Riders | Location RPS | Daily Updates (`8 h` shift/rider) | Raw Daily Volume (@ `200 B/update`) |
|---:|---:|---:|---:|
| `100` *(Evaluation)* | `20` | `576,000` | `0.115 GB` |
| `500` | `100` | `2,880,000` | `0.576 GB` |
| `1,000` | `200` | `5,760,000` | `1.152 GB` |
| `5,000` | `1,000` | `28,800,000` | `5.760 GB` |
| `10,000` *(City Peak)* | `2,000` | `57,600,000` | `11.520 GB` |
| `25,000` | `5,000` | `144,000,000` | `28.800 GB` |
| `50,000` | `10,000` | `288,000,000` | `57.600 GB` |
| `100,000` | `20,000` | `576,000,000` | `115.200 GB` |

**5. Engineering Interpretation & Caveats:**

- **Fleet Population Caution:** The `57.6 million/day` estimate assumes `10,000` rider-shifts × `8 hours` (`80,000 rider-hours/day`). It does **not** equate peak concurrent riders (`10,000`) to total unique registered or daily active riders (staggered shifts may yield more unique riders with shorter overlapping hours).
- **Synchronization Bursts:** If riders or simulator loops fire simultaneously on 5-second wall-clock ticks (e.g., `:00`, `:05`, `:10`), instantaneous ingress spikes far above `20 RPS` (evaluation) or `2,000 RPS` (city peak)—potentially reaching up to `5×` the average within a single 1-second window. Jitter on client update timers mitigates thundering herds.

---

## 7. API Request Throughput

Each completed order generates the following assumed HTTP request count over its full lifecycle:

| Operation | Expected HTTP Requests / Order | Notes |
|---|---:|---|
| Create order | `1.0` | Customer checkout |
| Payment webhook | `1.0` | Provider callback (excludes retries) |
| Restaurant accepts order | `1.0` | `PLACED` → `ACCEPTED` |
| Restaurant marks `READY` | `1.0` | Triggers async dispatch |
| Rider accepts offer | `1.0` | Winning acceptance |
| Rider marks `PICKED_UP` | `1.0` | `READY` → `PICKED_UP` |
| Rider marks `DELIVERED` | `1.0` | `PICKED_UP` → `DELIVERED` |
| Customer retrieves order | `3.0` | Status polling/refreshes |
| Customer establishes tracking | `0.8` | Initial SSE open (`80%` adoption) |
| Customer asks AI support | `0.1` | `10%` of orders |
| **Total per Order** | **`10.9`** | *Full-lifecycle steady-state estimate* |

**1. Given Values:**

- Order-related requests/order: $k = 10.9$.
- Evaluation order rate: $2.5\text{ orders/s}$; location RPS $= 20$; offer polling RPS $= 100 / 5 = 20$.
- City average order rate: $0.578704\text{ orders/s}$ (→ `6.31` order-API RPS).
- City peak (`10×`) order rate: $5.787037\text{ orders/s}$; location RPS $= 2{,}000$; offer polling RPS $= 10{,}000 / 5 = 2{,}000$.

**2. Mathematical Formulas:**

$$\lambda_{\text{order-api}} = \lambda_{\text{order}} \times 10.9$$

$$\lambda_{\text{total}} = \lambda_{\text{order-api}} + \lambda_{\text{loc}} + \lambda_{\text{poll}}, \quad \lambda_{\text{headroom}} = \lambda_{\text{total}} \times 1.30$$

**3. Substitution & 4. Calculated Results:**

- **Evaluation (`120 s`):**
  - Order-related API: $2.5 \times 10.9 = \mathbf{27.25\text{ RPS}}$ (`3,270` requests in `120 s`).
  - Rider location: $\mathbf{20\text{ RPS}}$ (`2,400` requests).
  - Rider offer polling: $\mathbf{20\text{ RPS}}$ (`2,400` requests).
  - Combined HTTP: $27.25 + 20 + 20 = \mathbf{67.25\text{ RPS}}$ (`8,070` total requests in `120 s`).
  - With 30% headroom: $67.25 \times 1.30 = \mathbf{87.425 \approx 87.43\text{ RPS}}$ (`10,491` requests over `120 s`).
  - **Proposed initial evaluation load-testing target: `100 HTTP RPS`.**
- **City Peak (`10×` orders + `10,000` riders):**
  - Order-related API: $5.787037 \times 10.9 = \mathbf{63.0787 \approx 63.08\text{ RPS}}$.
  - Rider location: $\mathbf{2{,}000\text{ RPS}}$.
  - Rider offer polling: $\mathbf{2{,}000\text{ RPS}}$.
  - Combined HTTP: $63.0787 + 2{,}000 + 2{,}000 = \mathbf{4{,}063.0787 \approx 4{,}063.08\text{ RPS}}$.
  - With 30% headroom: $4{,}063.0787 \times 1.30 = \mathbf{5{,}282.0023 \approx 5{,}282\text{ RPS}}$.

| Metric | Evaluation | City Peak (`10×`) | Share at City Peak |
|---|---:|---:|---:|
| Order-related API RPS | `27.25` | `63.08` | `1.55%` |
| Rider location RPS | `20.00` | `2,000.00` | `49.22%` |
| Rider offer polling RPS | `20.00` | `2,000.00` | `49.22%` |
| **Total HTTP RPS** | **`67.25`** | **`4,063.08`** | `100%` |
| **With 30% headroom** | **`87.43`** | **`~5,282`** | — |
| Total HTTP requests (`120 s` eval) | `8,070` (`10,491` w/ headroom) | *Not applicable* | — |
| **Proposed evaluation load target** | **`100 HTTP RPS`** | — | — |

**5. Engineering Interpretation & Exclusions:**

- **Steady-State Assumption:** Multiplying `2.5` or `5.79 orders/s` by `10.9` assumes all lifecycle operations overlap within the modelled interval (steady state). During the opening seconds of a `120 s` burst, order creation dominates before pickup/delivery requests catch up.
- **Polling + Location Dominance:** At city peak, location updates + offer polling account for **`98.45%`** (`4,000 / 4,063.08`) of all HTTP requests (`59.48%` during evaluation). Pushing rider offers or keeping polling/locations off the transactional relational DB is the single highest-leverage scalability decision.
- **Excluded Traffic:** Ongoing SSE events streamed over already-open connections are excluded from HTTP request counts (accounted for in Sections 12–13). Also excluded: HTTP retries, SSE reconnects, login/JWT refreshes, rejected offers/acceptances, health checks, failed `4xx/5xx` requests, OpenAPI `/docs` fetches, and admin dashboard queries.

---

## 8. Dispatch Queue Throughput

**1. Given Values:**

- Initial dispatch jobs/sec = order arrival rate (`2.5/s` evaluation; `0.5787/s` city average; `5.7870/s` city peak `10×`).
- Assumed average offers per order: `2` (so `600` total attempts for 300 evaluation orders; `100,000` attempts/day for 50,000 orders).
- Active processing time per attempt: $T_p = 100\text{ ms} = 0.1\text{ s}$.
- Target worker utilization: $U = 0.70$ (`70%`).
- Stress target (evaluation, `10` attempts/order): $\lambda_{\text{stress}} = 25\text{ attempts/s}$.

**2. Mathematical Formula:**

$$\text{Theoretical max per slot} = \frac{1}{T_p} = 10\text{ attempts/s}, \quad \text{Sustainable per slot (70\%)} = 7\text{ attempts/s}$$

$$\text{Required processing slots} = \left\lceil \frac{\lambda_{\text{attempts}} \times T_p}{U} \right\rceil$$

**3. Scenario Table (Offer Attempts & Concurrency):**

| Attempts / Order (Retry Amplification) | Evaluation Attempts/s (`2.5 × k`) | Eval Slots (`⌈·⌉`) | City Peak Attempts/s (`5.787 × k`) | City Peak Slots (`⌈·⌉`) |
|---:|---:|---:|---:|---:|
| `1×` *(No retries)* | `2.5` | `1` | `5.79` | `1` |
| `2×` *(Baseline)* | `5.0` | `1` | `11.57` | `2` |
| `3×` | `7.5` | `2` | `17.36` | `3` |
| `5×` | `12.5` | `2` | `28.94` | `5` |
| **`10×` *(Stress)*** | **`25.0`** | **`4`** | **`57.87`** | **`9`** |

**4. Substitution for Evaluation Stress Target (`25 attempts/s`):**

$$\text{Required processing slots} = \left\lceil \frac{25 \times 0.1}{0.70} \right\rceil = \lceil 3.5714 \rceil = \mathbf{4\text{ concurrent processing slots}}$$

**5. Terminology Distinction:**

| Concept | Definition |
|---|---|
| **Worker Process** | Running OS/container process or JVM instance hosting one or more consumer loops. |
| **Processing Slot** | Single concurrent dispatch execution unit (thread / consumer task) handling one message at a time. |
| **Queue Message** | Persisted asynchronous command triggering discovery/dispatch for an order ID. |
| **Offer Attempt** | One cycle of finding an eligible rider and creating a 30-second delivery offer. |
| **Offer Expiration Job** | Lightweight scheduled check/sweep marking unanswered `PENDING` offers `EXPIRED` after `30 s`. |
| **Retry Scheduling** | Delayed re-enqueue with backoff when no riders are available or an offer expires/rejects. |

**6. Proposed Non-Blocking Dispatch Workflow:**

The 30-second offer acceptance window **must never occupy a worker slot**. If a worker slept for `30 s` awaiting acceptance, `25 attempts/s` would require `750` blocked workers instead of `4`. Required flow:

1. Discover an eligible rider (geospatial lookup + freshness + capacity filter).
2. Create the delivery offer in `PENDING` state.
3. Record its `expires_at = created_at + 30s` timestamp.
4. Acknowledge and complete the dispatch processing job immediately (`~100 ms`).
5. Independently detect and transition expired offers (`EXPIRED`) via scheduled sweep or delayed message.
6. Re-enqueue / redispatch with backoff when the order remains `READY` and unassigned.

*Caveat:* Real worker throughput depends on database latency, lock contention on hot rider/order rows, queue broker overhead, and GC pauses. **`4` slots is a preliminary sizing estimate, not a proven throughput guarantee.**

---

## 9. Rider Capacity Estimation

**1. Given Values & Formula:**

$$\text{Total assignment capacity} = R \times C_{\text{rider}}$$

- Evaluation: $R = 100$, $C_{\text{rider}} = 2 \implies 100 \times 2 = \mathbf{200\text{ simultaneous assignments}}$.
- City peak: $R = 10{,}000$, $C_{\text{rider}} = 2 \implies 10{,}000 \times 2 = \mathbf{20{,}000\text{ simultaneous assignments}}$.

**2. Saturation & Waiting Orders (Evaluation Burst):**

If all `300` evaluation orders transition to `READY` simultaneously before any active assignment finishes:

$$\text{Minimum waiting orders} = 300 - 200 = \mathbf{100\text{ orders}}$$

Those `100` orders must wait in the retryable dispatch queue with bounded backoff until existing assignments reach `DELIVERED` (or valid pre-pickup `CANCELLED`) and release capacity **exactly once** (`BR-15`, `NFR-026`).

**3. Sustainable Delivery Throughput vs. Simulator Throughput:**

| Scenario | Avg Assignment Duration ($W$) | Simultaneous Slots ($L$) | Sustainable Throughput ($L / W$) | Orders / minute | Classification |
|---|---:|---:|---:|---:|---|
| Evaluation (realistic) | `20 min` (`1,200 s`) | `200` | `0.1667 orders/s` | `10.0` | Derived Estimate |
| Evaluation (accelerated simulator) | `40 s` | `200` | `5.00 orders/s` | `300.0` | **Simulator Behaviour Only** |
| City peak (realistic) | `20 min` (`1,200 s`) | `20,000` | `16.67 orders/s` | `1,000.0` | Derived Estimate |

**4. Engineering Interpretation:**

- **Assignment vs. Delivery Completion Throughput:** Dispatch *assignment throughput* can quickly fill all `200` slots within seconds; *delivery completion throughput* is physically constrained by travel time (`200 / 1,200 = 0.1667 orders/s` realistically). Under the `40 s` **simulator** duration (strictly synthetic, **not** realistic physical delivery), `300` simultaneous orders clear in **two waves (`80 s` total if all start at `t=0`: 200 finish at `40 s`, next 100 finish at `80 s`)**, even though steady-state Little's Law yields `300 / 5 = 60 s`.
- **City-Peak Spatial Caveat:** At `10×` peak (`5.787 orders/s` × `1,200 s` = `6,944` active assignments), average city-wide utilization is only `34.7%` of `20,000` slots—yet **hyper-local zones** (dense restaurant hubs during dinner or rain) can still exhaust local rider capacity and accumulate waiting orders.
- **Zero-Violation Mandate:** Under all saturation scenarios, permitted duplicate active assignments = **`0`** (`NFR-020`) and permitted rider capacity violations = **`0`** (`NFR-021`).

---

## 10. Database Storage Estimation

*Note: Relational row sizes below are preliminary logical estimates using **decimal units** (`1 KB = 1,000 B`). PostgreSQL is referenced as an illustrative future measurement target, not a finalized Phase 04 schema commitment.*

**1. Per-Order Storage Breakdown (Sum = `5,000 bytes`):**

| Record Group | Estimated Bytes / Order | Assumptions |
|---|---:|---|
| Order record | `500 B` | IDs, status, coordinates, totals, timestamps |
| Order items | `750 B` | `3 items × 250 B` average |
| Payment record | `350 B` | Amount (minor units), currency, status, provider ref |
| Payment events | `700 B` | `~2 webhook/attempt records × 350 B` |
| Status transition history | `600 B` | `~5–6 lifecycle audit rows` |
| Delivery offers | `600 B` | `2 offers/order × 300 B` |
| Delivery assignment record | `300 B` | Rider ref, timestamps, capacity release flag |
| Idempotency record | `400 B` | Customer-scoped key, payload hash, response ref |
| Dispatch records / outbox metadata | `400 B` | Queue/job state and retry metadata |
| Additional metadata | `400 B` | Audit fields, notes, correlation IDs |
| **Total per Completed Order** | **`5,000 B` (`5 KB`)** | *Verified exact sum = `5,000 B`* |

**2. Storage Growth Projection (50,000 orders/day, +40% index/padding/bloat overhead):**

$$\text{Raw} = N_{\text{day}} \times d \times 5{,}000\text{ B}, \quad \text{With overhead} = \text{Raw} \times 1.40$$

| Duration | Orders | Raw Storage (Decimal) | With 40% Overhead (Decimal) | Binary Equiv. w/ Overhead (`GiB`) |
|---|---:|---:|---:|---:|
| `1 day` | `50,000` | `250 MB` | `350 MB` | `0.33 GiB` |
| `7 days` | `350,000` | `1.75 GB` | `2.45 GB` | `2.28 GiB` |
| `30 days` | `1,500,000` | `7.50 GB` | `10.50 GB` | `9.78 GiB` |
| `90 days` | `4,500,000` | `22.50 GB` | `31.50 GB` | `29.34 GiB` |
| `180 days` | `9,000,000` | `45.00 GB` | `63.00 GB` | `58.67 GiB` |
| `365 days` | `18,250,000` | `91.25 GB` | `127.75 GB` | `118.98 GiB` |

- **Evaluation Run (`300 orders`):** Raw $= 300 \times 5{,}000\text{ B} = \mathbf{1.5\text{ MB}}$; with 40% overhead $= 1.5 \times 1.40 = \mathbf{2.1\text{ MB}}$.

**3. Explicit Exclusions (Not Final Physical DB Size):**

These estimates **exclude**: automated backups/snapshots, read replicas, Write-Ahead Logs (WAL) & replication slots, persistent historical rider GPS breadcrumbs (if archived to DB), long-running AI support conversation histories, operational analytics tables, and MVCC/vacuum bloat exceeding 40%.

**4. Future Measurement Method (PostgreSQL example):**

```sql
SELECT pg_size_pretty(pg_database_size(current_database()));
SELECT relname, pg_size_pretty(pg_total_relation_size(relid))
FROM pg_catalog.pg_statio_user_tables
ORDER BY pg_total_relation_size(relid) DESC;
```

---

## 11. Redis Memory Estimation

*Note: Redis and Redis Streams are used as **illustrative in-memory modelling baselines**. As of Phase 04 ([ADR-004](03-architecture-decisions.md#adr-004-postgresql-backed-dispatch-queue)), a **PostgreSQL-backed durable job queue** supersedes Redis Streams as the selected primary dispatch queue; the Redis Streams calculation below is retained solely as a historical illustrative alternative.*

### 11.1 Strategy Comparison: Permanent History vs. Latest Location

1. **Approach A — Retain Every Historical Location Update (`200 B/update`, `57.6M updates/day`):**
   - Daily: $57{,}600{,}000 \times 200\text{ B} = 11.52 \times 10^9\text{ B} = \mathbf{11.52\text{ GB}}$.
   - Monthly (`30 days`): $11.52 \times 30 = \mathbf{345.6\text{ GB}}$.
   - Yearly (`365 days`): $11.52 \times 365 = 4{,}204.8\text{ GB} = \mathbf{4.2048\text{ TB}}$ (`≈ 4.205 TB`, or `3.824 TiB`).
   - *Conclusion:* Keeping every 5-second coordinate permanently in RAM is cost-prohibitive and unnecessary for live dispatch/tracking.

2. **Approach B — Retain Latest Location + Freshness Metadata per Rider (`500 B/rider`):**

| Riders | Raw Memory (Decimal) | Notes |
|---:|---:|---|
| `100` *(Evaluation)* | `50 KB` | Negligible |
| `1,000` | `500 KB` | Negligible |
| `5,000` | `2.5 MB` | Trivial |
| `10,000` *(City Peak)* | `5 MB` | **`2,304×` smaller** than 1 day of raw history (`11.52 GB`) |
| `50,000` | `25 MB` | Easily fits in single small instance |
| `100,000` | `50 MB` | Moderate |
| `1,000,000` | `500 MB` | Single-node feasible |

### 11.2 Additional Memory Components & Illustrative Queue Estimate

Real in-memory process footprint adds:
- Geospatial indexes (e.g., sorted sets / geohash entries).
- Rider freshness/heartbeat TTL keys and online sets.
- Dispatch queues or stream backlogs + consumer-group pending-entry metadata.
- Rate-limiting counters (if bonus `B3` is enabled) and ephemeral tracking pub/sub buffers.
- Client output buffers (especially slow consumers), allocator overhead, and memory fragmentation.

**Illustrative Partial Dataset Scenario (Not Total Process Memory):**

$$100{,}000\text{ stream entries} \times 500\text{ B} = \mathbf{50\text{ MB}}$$

$$50\text{ MB (stream backlog)} + 5\text{ MB (10,000 riders latest location)} = \mathbf{55\text{ MB}}\text{ (}52.45\text{ MiB)}$$

*Disclaimer:* `55 MB` covers only those two datasets—**not** total Redis RSS/process memory (which must include `maxmemory` policy headroom, AOF/RDB fork copy-on-write overhead if persistence is enabled, client buffers, and fragmentation).

**Future Measurement Commands (placeholder key names):**

```redis
MEMORY USAGE <rider_location_key>
MEMORY USAGE <dispatch_stream_key>
INFO memory
```

---

## 12. Real-Time Connection Estimation

**Little's Law:** $L = \lambda \times W$, where:
- $L$ = average number of concurrent active orders or tracking connections.
- $\lambda$ = average arrival rate (orders or tracking subscriptions per second).
- $W$ = average residence time / duration in seconds.

**1. Given Values:**

- Average order arrival rate: $\lambda_{\text{avg}} = 0.578704\text{ orders/s}$; `10×` peak: $\lambda_{\text{peak}} = 5.787037\text{ orders/s}$.
- Active order lifecycle: $W_{\text{order}} = 30\text{ min} = 1{,}800\text{ s}$.
- Tracking subscription adoption: $p_{\text{track}} = 0.80$ (`80%`).
- Tracking subscription duration: $W_{\text{track}} = 20\text{ min} = 1{,}200\text{ s}$.

**2. Calculations:**

- Average active orders: $0.578704 \times 1{,}800 = 1{,}041.67 \approx \mathbf{1{,}042}$.
- Average concurrent tracking connections: $(0.578704 \times 0.80) \times 1{,}200 = 555.56 \approx \mathbf{556}$.
- Estimated peak tracking connections (`10×`): $(5.787037 \times 0.80) \times 1{,}200 = 5{,}555.56 \approx \mathbf{5{,}556}$.
- Peak with 30% headroom: $5{,}555.56 \times 1.30 = 7{,}222.22 \approx \mathbf{7{,}222}$ → rounded city-scale design target: **`7,500`**.
- Evaluation tracking connections: $300 \times 0.80 = \mathbf{240}$ (full evaluation tracking stress target: **`300`**).

| Metric | Value | Classification |
|---|---:|---|
| Average active orders | `1,042` | Derived Estimate (Little's Law) |
| Average concurrent tracking connections | `556` | Derived Estimate (Little's Law) |
| Estimated peak tracking connections (`10×`) | `5,556` | Derived (sustained `>= 20 min` assumption) |
| Peak with 30% headroom | `7,222` | Derived Estimate |
| Rounded city-scale design target | **`7,500`** | Proposed Target |
| Estimated evaluation connections (`80%`) | `240` | Derived Estimate |
| Full evaluation tracking target (`100%`) | **`300`** | Proposed Target |

**3. Hypothetical Connection Memory Overhead (`32 KB` decimal = `32,000 B` per connection):**

- `300` connections: $300 \times 32{,}000\text{ B} = \mathbf{9.6\text{ MB}}$ (`9.375 MiB` at `32 KiB`).
- `7,500` connections: $7{,}500 \times 32{,}000\text{ B} = \mathbf{240\text{ MB}}$ (`234.375 MiB` at `32 KiB`).

*(Explicitly hypothetical—actual memory depends on servlet/reactive runtime, TLS session buffers, and JVM thread/object overhead.)*

**4. Validity Condition & Operational Considerations:**

- Little's Law at `10×` peak (`5,556`) holds only when elevated arrivals persist for at least `~20 minutes` so connections accumulate to steady state; it must **not** be applied blindly to brief spikes.
- Additional qualitative factors: JVM heap & thread-stack sizing (blocking servlet threads vs. async/non-blocking/virtual threads), OS TCP socket buffers, slow-client backpressure/eviction, graceful heartbeat cleanup on disconnect, reconnect thundering herds, and OS file descriptor limits (`ulimit -n`).

---

## 13. Network Bandwidth Estimation

**Mathematical Formulas:**

$$\text{Bytes/sec} = \text{Operations/sec} \times \text{Payload bytes}, \quad \text{Bits/sec} = \text{Bytes/sec} \times 8$$

**1. Payload-Only Bandwidth Calculations (Decimal `Kbps` / `Mbps`):**

- **Evaluation location ingress:** `20 updates/s × 200 B = 4,000 B/s` × `8` = `32,000 bps` = **`32 Kbps`** *(Ingress)*.
- **City peak location ingress:** `2,000 updates/s × 200 B = 400,000 B/s` × `8` = `3,200,000 bps` = **`3.2 Mbps`** *(Ingress)*.
- **City peak tracking egress** (using unrounded `5,555.56` peak tracking connections, 1 SSE event every `5 s` = `1,111.11 events/s`):
  `1,111.11 × 300 B = 333,333.33 B/s` × `8` = `2,666,666.67 bps` = **`2.67 Mbps`** *(Egress)*.
  *(Note: At the rounded `7,500`-connection design target, tracking egress equals `3.60 Mbps`.)*
- **Combined location + tracking payload:** `3.20 + 2.6667 = 5.8667` ≈ **`5.87 Mbps`**.
- **Combined with 30% headroom:** `5.8667 × 1.30 = 7.6267` ≈ **`7.63 Mbps`**.
- *Reference (Evaluation tracking egress):* `240 / 5 × 300 B × 8 = 115.2 Kbps` (`300 / 5 × 300 B × 8 = 144 Kbps`).

| Metric | Direction | Estimated Payload Bandwidth |
|---|---|---:|
| Evaluation location ingress (`100` riders) | Ingress | **`32 Kbps`** |
| City peak location ingress (`10,000` riders) | Ingress | **`3.2 Mbps`** |
| City peak tracking egress (`5,556` conns) | Egress | **`2.67 Mbps`** *(or `3.60 Mbps` at `7,500` conns)* |
| Combined location + tracking traffic | Ingress + Egress | **`5.87 Mbps`** |
| Combined with 30% headroom | Ingress + Egress | **`7.63 Mbps`** |

**2. Engineering Interpretation & Excluded Overhead:**

These values measure **application payload bytes only**, *not* total NIC/cloud egress bandwidth. Excluded traffic includes: HTTP/1.1 or HTTP/2 headers, Bearer JWT tokens (often `300–1,000 B` per request!), TLS encryption/handshake framing, TCP/IP packet headers, order API JSON responses, rider offer polling responses, DB/Redis internal wire traffic, external AI provider requests, SSE heartbeats/comments, reconnects, and status change events. Total wire bandwidth during evaluation and peak is typically multiple times larger than raw payload alone.

---

## 14. Database Connection Estimation

**1. Given Values & Little's Law:**

- Initial HTTP load-testing target: `100 RPS`.
- Assumed fraction requiring a relational DB connection: `60%`.
- Assumed average connection holding time per DB-using request: $W_{\text{db}} = 30\text{ ms} = 0.030\text{ s}$.

$$\lambda_{\text{db}} = 100 \times 0.60 = \mathbf{60\text{ req/s}}, \quad L_{\text{db}} = 60 \times 0.030 = \mathbf{1.8\text{ average active connections}}$$

**2. Proposed Initial Connection Pool Configuration:**

| Configuration | Initial Value | Rationale |
|---|---:|---|
| Minimum idle connections | `2` | Covers baseline steady traffic |
| Maximum pool size | `10` | Headroom for bursts, concurrent dispatch slots, and background sweeps |
| Dispatch processing slots | `4` | Matches Section 8 stress estimate |
| Connection acquisition timeout | `3 seconds` | Fails fast instead of piling up blocked request threads |

**3. City-Peak Hot-Path Check:**

If `60%` of city-peak HTTP traffic (`5,282 RPS` w/ headroom) hit the relational DB directly for `30 ms`, Little's Law would demand `3,169 × 0.030 ≈ 95.1` average active connections (and far higher under bursts), risking pool exhaustion. In contrast, if high-frequency rider location updates and offer polling are served via in-memory/Redis storage and only order-lifecycle APIs (`~82 RPS` w/ headroom) hit the relational DB, average DB concurrency drops to `~1.48` connections!

**4. Mandatory Connection-Hygiene Constraints:**

- **Average `1.8` ≠ sufficient pool of `2`:** Bursts, lock waits, dispatch worker slots (`4`), background expiry/offline sweeps, and provider connection caps justify starting at `max = 10` and verifying under load.
- **No DB connections during SSE:** Long-lived tracking connections must never pin a database connection while streaming.
- **No DB transactions across offer waits:** Waiting up to `30 s` for rider acceptance must never keep a transaction open.
- **No DB connections during AI HTTP calls:** External LLM provider latency must never hold relational pool slots.
- Final pool size must be tuned against measured query latency and DB provider `max_connections` limits in Phase 08+.

---

## 15. Infrastructure Requirements

### 15.1 Initial Competition Deployment (Proposed Starting Configuration)

| Component | Proposed Allocation | Notes |
|---|---|---|
| Application CPU | `1–2 vCPU` | Single backend instance initially |
| Application memory | `1–2 GB` | JVM heap + metaspace + GC + OS overhead |
| Database memory | `512 MB–1 GB` | Shared buffers + connection memory |
| Database storage | `1–5 GB` | Evaluation uses `~2.1 MB`; headroom covers WAL, indexes, logs |
| Redis memory | `128–256 MB` | Covers latest rider locations (`50 KB` eval / `5 MB` city peak) + overhead |
| Dispatch processing slots | `4` | Per Section 8 (`25 attempts/s` stress estimate) |
| Database connection pool | `10` (min idle `2`) | Per Section 14 (`3 s` acquire timeout) |
| Concurrent tracking test target | `300` | Full evaluation fleet tracking |
| HTTP load-testing target | `100 RPS` | Covers `87.43 RPS` eval + headroom |
| Application instances | `1` initially | Stateless design preserves future scale-out |

*Preliminary Combined Host Estimate:* A single host/VM with approximately **`2 vCPU` and `4 GB RAM`** is a reasonable starting envelope for local/competition deployment when accounting for OS, container runtime, JVM, DB, Redis, and networking overhead—**subject to actual measurement under load**.

### 15.2 Environment Separation

| Tier | Scope & Requirements |
|---|---|
| **1. Local Development** | Developer machine running app + containerized DB/Redis/queue dependencies; minimal RAM/CPU footprint; deterministic tests and simulator (`200` / `300` orders). |
| **2. Competition Deployment** | Single-instance `1–2 vCPU`, `4 GB RAM` class host (or managed free/starter DB + Redis + app container); must sustain `100 HTTP RPS`, `300` orders in `120 s`, `100` riders, `300` tracking streams, and expose `/docs`. |
| **3. City-Scale Production (Conceptual Only)** | Horizontal stateless API replicas behind load balancer; independent dispatch worker pool (`9+` slots at `10×` peak stress); dedicated primary + replica relational DB with WAL backups and I/O sizing; Redis Sentinel/Cluster for HA and shared pub/sub tracking fan-out across app instances; centralized metrics/logs/alerts; connection pooling proxy (e.g., PgBouncer if scaling instances); disaster recovery testing. |

*No cloud provider is finalized and no infrastructure is provisioned in Phase 03.*

---

## 16. Potential Bottlenecks

Prioritize **correctness and data consistency invariants (`NFR-020`–`NFR-026`)** before performance optimizations.

| # | Bottleneck | Cause | Expected Impact | Proposed Mitigation | Future Verification Method |
|---|---|---|---|---|---|
| 1 | High-frequency rider location writes | `20–2,000+ RPS` every `5 s` hitting disk-backed DB tables | DB CPU/IOPS saturation, WAL bloat, lock contention | Keep hot latest-location writes in memory (e.g., Redis); avoid persisting every tick to OLTP tables | Load test at `20` and `2,000` mock RPS monitoring DB IOPS & P95 latency |
| 2 | Nearby rider discovery | Repeated full-table distance scans over all riders | Slow dispatch (`> 2 s`) and high CPU under peak | Use geospatial indexing (`GEO` / spatial index) filtered by online freshness & capacity | Benchmark discovery latency at `100`, `1,000`, `10,000` riders |
| 3 | Concurrent delivery offer acceptance | Two riders/requests race to accept the same order | Duplicate active rider assignments (`BR-07` violation) | Atomic conditional DB update / unique partial index on active assignment / row lock | Multi-threaded concurrency integration test (`G1` / `AC-05`) |
| 4 | Rider capacity contention | Rider with `1` slot left accepts `2` offers concurrently | Active assignments exceed rider capacity (`BR-08` violation) | Atomic conditional increment (`WHERE active < max`) or row-level lock on rider record | Parallel double-accept integration test (`G1` / `AC-06`) |
| 5 | Offer expiration handling | Delayed/missing sweeps or race between expiry and late accept | Stale offers accepted (`BR-12`) or stranded orders | Validate `expires_at > NOW()` inside accept transaction + periodic expiry sweep | Boundary TTL acceptance tests (`AC-04`) |
| 6 | Unavailable riders & repeated retries | Peak saturation or zero riders in radius triggers immediate re-enqueue | Tight spin loop exhausting CPU, queue, and DB | Bounded exponential/jittered backoff; check order eligibility before retry | Saturation test with `300` orders / `100` riders (`AC-05`, `AC-06`) |
| 7 | Duplicate queue messages | At-least-once broker delivery or recovery sweep overlap | Duplicate active offers or double dispatch work | Idempotent consumer checks (verify order `READY`, unassigned, no active `PENDING` offer) | Inject duplicate dispatch messages & assert single offer/assignment (`AC-11`) |
| 8 | Unbounded queue growth | Offers/retries outpace worker drain or stale orders linger | OOM in broker/Redis, rising dispatch lag | Bound retries, drop cancelled/ineligible jobs, alert on queue depth & age | Soak test under sustained `25+ attempts/s` & zero-rider period |
| 9 | Rider offer polling traffic | `100%` of riders polling every `5 s` (`49%` of peak HTTP) | Unnecessary read load and network egress | Serve from cache/index or transition to push/SSE notifications in future iterations | Measure read latency and CPU under `100+` polling clients |
| 10 | Long-lived SSE connections | `300–7,500` open streaming sockets held for `20 min` | Thread exhaustion, open file descriptor exhaustion (`ulimit`) | Non-blocking/async streaming, no pinned DB connections, configure OS `ulimit -n` | Open `300+` concurrent SSE clients & monitor FD/heap counts |
| 11 | Slow tracking clients | Mobile network drops/stalls leaving unconsumed write buffers | Memory spikes and stalled fan-out publishers | Per-client write timeouts, bounded send buffers, drop-oldest/disconnect slow consumers | Simulate throttled/stalled SSE consumers under load |
| 12 | Database connection pool exhaustion | Slow queries, locks, or external I/O inside DB transactions | Cascading `3 s` timeouts across all HTTP endpoints | Keep transactions tiny; never hold DB conns across SSE, `30 s` waits, or LLM calls | Monitor pool active/pending counts during `100 RPS` load test |
| 13 | AI provider latency | External LLM responses taking seconds | Blocked worker threads and poor API P95 | Strict HTTP timeout, isolated executor/client pool, async/bounded concurrency | Fault-injection latency test against mock AI endpoint |
| 14 | AI provider outages | Rate limits, `5xx`, or DNS/network failure | Failing customer support endpoint or hallucinated replies | Graceful deterministic fallback summarizing authoritative order data (`FR-084`) | Disable AI mock & assert factual fallback response (`AC-10`) |
| 15 | Application restarts | Deployments or crashes mid-dispatch / mid-tracking | Dropped in-memory offers, stranded `READY` orders, dropped SSE | Durable DB/queue state, startup/periodic orphan recovery sweep, SSE client auto-reconnect | Kill/restart app mid-eval burst & verify recovery (`AC-11`, `NFR-016`) |
| 16 | Synchronized rider updates | Clients/simulator firing simultaneously on exact `5 s` ticks | Micro-bursts (`3–5×` average RPS) causing latency spikes | Add random client-side jitter (`±0.5 s`); buffer spikes via async pool/headroom | Compare bursty vs. jittered `100`-rider simulator runs |

---

## 17. Final Capacity Summary

> **Evidence Notice:** All values below represent **requirements, modelling assumptions, derived estimates, or proposed targets**. **Actual measured capacity = Not yet measured** (no implementation or benchmarking exists in Phase 03).

| Metric | Evaluation Workload (`100` riders, `300` orders, `120 s`) | Average City Workload (`50,000/day`) | Estimated Peak City Workload (`10×` orders, `10,000` riders) | Proposed Capacity Target | Units & Conditions |
|---|---:|---:|---:|---:|---|
| Order creation rate | `2.5` (`3.25` w/ +30%) | `0.579` | `5.787` (`7.523` w/ +30%) | **`8`** (peak city) | orders/sec; rounded up from `7.523` |
| Simulator order load (`G2`) | `200` orders / `100` riders *(distinct)* | Not applicable | Not applicable | Not estimated | `1.67 RPS` over `120 s` (`80 s` @ `2.5 RPS`) |
| Location update rate | `20` (`2,400` total) | Not estimated *(shift-dependent)* | `2,000` (`57.6M/day` @ 8 h) | `>= 20` (eval) | req/sec (`5 s` interval) |
| Order-related HTTP API | `27.25` | `6.31` | `63.08` | Included in HTTP total | req/sec (`10.9 req/order` steady state) |
| Rider offer polling | `20` | Not estimated | `2,000` | Included in HTTP total | req/sec (`5 s` polling interval) |
| Combined HTTP RPS | `67.25` (`87.43` w/ +30%) | Not estimated | `4,063.08` (`~5,282` w/ +30%) | **`100`** (eval target) | req/sec; excludes SSE events & overhead |
| Dispatch offer attempts (`2×` base / `10×` stress) | `5.0` base / `25.0` stress | `1.16` base / `5.79` stress | `11.57` base / `57.87` stress | **`4` slots** (eval stress) | attempts/s @ `100 ms`, `70%` util (`9` city peak stress) |
| Simultaneous rider assignment slots | `200` (`100` waiting if burst) | Not estimated | `20,000` (`~6,944` used @ `20 min`) | `0` violations | slots (`capacity = 2/rider`) |
| Sustainable delivery rate (`20 min` avg) | `0.1667` *(sim `40 s`: `5.0`)* | Not estimated | `16.67` | — | orders/sec |
| Relational DB storage (`+40%` overhead) | `2.1 MB` (`1.5 MB` raw) | `350 MB/day` (`127.75 GB/yr`) | Not estimated *(sustained `10×` N/A)* | `1–5 GB` (eval) | decimal bytes; excludes WAL/backups |
| Redis location data (`500 B/rider`) | `50 KB` | Not estimated | `5 MB` (`55 MB` w/ 100k stream) | `128–256 MB` (eval) | partial dataset, not full RSS |
| Concurrent tracking connections | `240` (`80%`) / `300` (`100%`) | `556` | `5,556` (`7,222` w/ +30%) | **`300`** eval / **`7,500`** city | Little's Law (`20 min` duration) |
| Connection memory (`32 KB/conn`, hyp.) | `9.6 MB` (`300` conns) | `17.8 MB` (`556` conns) | `240 MB` (`7,500` conns) | Not estimated | hypothetical decimal bytes |
| Payload bandwidth (loc ingress + SSE egress) | `32 Kbps` in + `115.2 Kbps` out | Not estimated | `3.2` in + `2.67` out = `5.87` (`7.63` w/ +30%) | Not estimated | Mbps decimal; excludes headers/TLS/JWT |
| Active DB connections (`60%` DB, `30 ms`) | `1.8` avg (@ `100 RPS`) | Not estimated | `~95.1` if loc/poll hit DB / `~1.48` if cached | **`10` max (`2` min idle)** | pool connections (`3 s` timeout) |
| Initial deployment host | `1–2 vCPU`, `4 GB RAM` class | — | Scale-out required | `1` app instance (eval) | preliminary envelope; unmeasured |
| Actual measured capacity | *Not measured* | *Not measured* | *Not measured* | — | Pending Phase 08+ benchmarking |

---

## 18. Independent Calculation Verification

Every numerical calculation in Sections 4–17 was independently computed and cross-checked using Python (`python -c`, no permanent script added to the repository) with unrounded intermediate precision.

| Section | Checked Items | Independent Verification Result |
|---|---|---|
| Sec. 4 Order Throughput | `50,000 / {24, 1440, 86400}`, `86,400 / 50,000` | `2,083.33/hr`, `34.72/min`, `0.578704/s`, `1.728 s` (exact) — **MATCH** |
| Sec. 5 Peak Traffic | `1×, 3×, 5×, 10×, 20×, 50×`, `×1.3`, `300/120` | `0.579`, `5.787`, `7.523` (`→ 8`), `2.5`, `3.25` — **MATCH** |
| Sec. 6 Rider Locations | `60/5`, `3600/5`, `8×720`, `100/5`, `10k/5`, `10k×5760`, scaling table | `12/min`, `720/hr`, `5,760/8h`, `20 RPS`, `2,400`, `2,000 RPS`, `57.6M/day` — **MATCH** |
| Sec. 7 API Throughput | Sum `1+1+1+1+1+1+1+3+0.8+0.1`, eval & peak totals, `×1.3` | `10.9`, `27.25 / 67.25 / 87.425`, `63.0787 / 4,063.0787 / 5,282.0023` — **MATCH** |
| Sec. 8 Dispatch Queue | `1/0.1`, `ceil(25×0.1/0.7)`, `1–10×` scenarios | `3.5714 → 4` slots (eval stress), `57.87/s → 9` slots (city peak stress) — **MATCH** |
| Sec. 9 Rider Capacity | `100×2`, `300-200`, `200/1200`, `200/40`, wave timing | `200`, `100` waiting, `0.1667/s`, `5.0/s` (steady state; `80 s` discrete 2-wave spike noted) — **MATCH** |
| Sec. 10 DB Storage | 10-row sum, `1–365d ×1.4`, `300 × 5,000`, binary `GiB` | Exact sum `5,000 B`; `250/350 MB` .. `91.25/127.75 GB` (`118.98 GiB`); eval `1.5/2.1 MB` — **MATCH** |
| Sec. 11 Redis Memory | `57.6M×200B`, `×30`, `×365`, `R×500B`, `100k×500B+5MB` | `11.52 GB`, `345.6 GB`, `4.2048 TB` (`3.824 TiB`), `50 KB..500 MB`, `55 MB` (`52.45 MiB`) — **MATCH** |
| Sec. 12 Real-Time Conns | Little's Law `λW`, `×1.3`, `300×32KB`, `7500×32KB` | `1,042`, `556`, `5,556`, `7,222` (`→ 7,500`), `240 / 300`, `9.6 MB / 240 MB` — **MATCH** |
| Sec. 13 Bandwidth | `20×200×8`, `2000×200×8`, `(5555.56/5)×300×8`, sum, `×1.3` | `32 Kbps`, `3.2 Mbps`, `2.67 Mbps`, `5.87 Mbps`, `7.63 Mbps` *(also noted `3.60 Mbps` at `7,500` conns)* — **MATCH** |
| Sec. 14 DB Connections | `100×0.6×0.03`, peak hot-path check | `60 req/s`, `1.8` avg active conns (`~95.1` if loc/poll hit DB vs `~1.48` cached) — **MATCH** |

*Notable Refinements Applied Over the Base Roadmap:*
1. Added exact `5,000 B` itemized DB table summing cleanly to `5,000 B`.
2. Explicitly documented decimal (`GB`/`TB`/`MB`) vs. binary (`GiB`/`TiB`/`MiB`) conversions.
3. Highlighted the `5,556`-connection (`2.67 Mbps`) vs. `7,500`-connection (`3.60 Mbps`) SSE egress distinction.
4. Highlighted discrete 2-wave completion (`80 s`) vs. steady-state Little's Law (`60 s`) for `300` simultaneous orders at `40 s` simulator duration.
5. Flagged the Phase 02 `FR-097`/`NFR-040` (`300` simulator orders) vs. Phase 03 brief (`200` simulator orders) discrepancy without altering Phase 02 docs.
6. Added city-peak DB connection sanity check (`95.1` vs `1.48` active connections) quantifying why location/polling should stay off the transactional DB hot path.

---

## 19. Technical Walkthrough Preparation

1. **How much HTTP traffic is expected?**
   During the `120 s` evaluation (`300` orders, `100` riders), estimated steady-state load is **`67.25 HTTP RPS`** (`87.43 RPS` with 30% headroom), motivating a **`100 HTTP RPS`** initial load-testing target. At assumed city peak (`10×` orders + `10,000` riders), total HTTP load reaches **`~4,063 RPS`** (`~5,282 RPS` with headroom)—excluding ongoing SSE event frames, headers, TLS, and retries.
2. **Why are location updates more demanding than order creation?**
   Order creation is only `2.5 RPS` in evaluation (`5.79 RPS` at city peak), whereas `5 s` location heartbeats + `5 s` offer polling generate **`40 RPS`** (`59.5%`) in evaluation and **`4,000 RPS`** (`98.45%`) at city peak. Keeping high-frequency location/polling off the transactional relational DB prevents `~95+` avg active DB connections and heavy WAL bloat.
3. **What happens when 300 orders compete for 200 available assignment slots?**
   `100 riders × 2 capacity = 200` max simultaneous slots, so at least **`100` orders must wait** when all `300` are ready simultaneously. Concurrency-safe atomic checks enforce `0` duplicate assignments and `0` capacity overflows; waiting orders remain in the retryable dispatch queue with backoff until `DELIVERED` (or valid pre-pickup `CANCELLED`) releases capacity once.
4. **How were concurrent tracking connections estimated?**
   Using Little's Law ($L = \lambda \times W$) with `80%` adoption and `20 min` (`1,200 s`) tracking duration: average city tracking is `0.5787 × 0.80 × 1,200 ≈ 556` connections, and sustained `10×` peak is `5.787 × 0.80 × 1,200 ≈ 5,556` (`7,222` w/ +30% headroom → **`7,500`** target). For evaluation, `80%` of `300` is `240`, rounded up to **`300`** full-fleet tracking target.
5. **Why must dispatch workers avoid blocking for 30 seconds?**
   At `25 attempts/s` stress, holding a worker thread during the `30 s` offer TTL would require `25 × 30 = 750` blocked workers. Completing the job immediately (`~100 ms`) after writing `expires_at` and handling expiry/retries asynchronously keeps concurrency at just **`4` processing slots** (`70%` target utilization).
6. **Why retain only the latest rider coordinates in memory?**
   Storing every `5 s` update permanently for `10,000` riders × `8 h/day` consumes **`11.52 GB/day` (`4.205 TB/year`)** raw, whereas latest-location state at `500 B/rider` requires only **`5 MB`**—a **`2,304×` reduction** in daily memory footprint. Historical breadcrumb archiving, if ever needed, belongs in cold/time-series storage, not RAM.
7. **How was database storage estimated?**
   Summing itemized logical row sizes (order, 3 items, payment, payment events, status history, 2 offers, assignment, idempotency, dispatch/outbox, metadata) yields `5,000 B/order`. At `50,000 orders/day` + `40%` index/bloat overhead, storage grows `350 MB/day` (`10.5 GB/month`, `127.75 GB/year` decimal). Evaluation (`300` orders) needs only `~2.1 MB` before WAL/backups/OS overhead.
8. **What determines database connection pool size?**
   Not average concurrency alone! Little's Law at `100 RPS × 60% DB × 30 ms` gives `1.8` average active connections, yet instantaneous bursts, lock waits, `4` dispatch slots, and background sweeps require headroom—so we start at **`max = 10` (`min idle = 2`, `3 s` timeout)** and never hold DB connections across SSE streams, `30 s` offer waits, or external LLM calls.
9. **Why is 100 RPS an initial testing target rather than a proven limit?**
   `100 RPS` is a derived ceiling above `87.43 RPS` (`67.25 × 1.30`). Until the application is built and benchmarked against real DB indexes, JVM GC, TLS, JWT parsing, and Redis/broker latency, actual max sustainable RPS is **unknown**.
10. **How will infrastructure sufficiency be validated?**
    During Phase 08+, run reproducible load tests (`G2` simulator + concurrency tests `G1`) against the deployed `1–2 vCPU / 4 GB RAM` candidate while measuring P95 latencies, `MEMORY USAGE` / `INFO memory`, PostgreSQL `pg_total_relation_size`, connection-pool saturation, FD limits, queue depth, and verifying **zero violations** across all seven consistency invariants (`NFR-020`–`NFR-026`).

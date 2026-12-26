# Tomato Live — Non-Functional Requirements Specification

> [!NOTE]
> **Status Disclaimer:** Performance, scalability, and reliability metrics listed below are **target specifications** to guide Phase 03–08 architecture, implementation, and benchmarking. **No application code or load testing has been executed in Phase 02**, and no target is claimed as achieved. Where targets are engineering proposals rather than explicit competition rules, they are labeled **Proposed Target**.

## 1. Performance & Timing Requirements (`NFR-001`–`NFR-007`)

| ID | Category | Requirement Specification | Target Metric | Source / Classification |
|---|---|---|---|---|
| NFR-001 | Performance | Standard REST API endpoints (order creation, status updates, order queries, support queries excluding external LLM tail latency) shall meet response latency targets under nominal city workload. | P95 `<= 300 ms` | Proposed Target |
| NFR-002 | Performance | Rider location ingestion requests shall execute with low latency without synchronous dispatch blocking. | P95 `<= 200 ms` | Proposed Target |
| NFR-003 | Performance | Asynchronous dispatch from `READY` status transition to first delivery offer creation shall execute promptly when eligible riders exist. | P95 `<= 2 seconds` | Proposed Target |
| NFR-004 | Performance | Live tracking updates (location and recalculated ETA) shall propagate from ingestion to active customer tracking listeners rapidly. | P95 `<= 1 second` | Proposed Target |
| NFR-005 | Timing | Delivery offers shall expire automatically after a fixed acceptance window. | `30 seconds` | Confirmed Competition Constraint (`M4`, `BR-09`) |
| NFR-006 | Timing | Rider offline detection shall mark riders offline when no location update arrives within the freshness window. | `60 seconds` | Confirmed Competition Constraint (`M3`, `BR-10`) |
| NFR-007 | Performance | Rider location ingestion shall sustain continuous 5-second updates for at least 100 active moving riders. | `>= 20 updates/sec` sustained | Confirmed / Proposed Target (`M3`) |

## 2. Scalability Requirements (`NFR-008`–`NFR-011`)

| ID | Category | Requirement Specification | Target Metric | Source / Classification |
|---|---|---|---|---|
| NFR-008 | Scalability | The system architecture shall support daily city-wide order throughput without data or queue degradation. | `50,000 orders/day` | Confirmed Problem Scale |
| NFR-009 | Scalability | The system shall process the burst evaluation workload smoothly without assignment corruption or queue starvation. | `300 orders in 120 seconds` | Confirmed Evaluation Target |
| NFR-010 | Scalability | The system shall support concurrent tracking and geospatial matching for at least 100 active moving riders during evaluation and scale beyond via stateless horizontal scaling. | `>= 100 active moving riders` | Confirmed Evaluation Target |
| NFR-011 | Scalability | Application API instances shall remain stateless (relying on shared persistence/messaging) to allow horizontal scaling under peak meal-hour traffic. | Stateless API tier | Proposed Target |

## 3. Reliability & Fault Tolerance (`NFR-012`–`NFR-016`)

| ID | Category | Requirement Specification | Target Metric | Source / Classification |
|---|---|---|---|---|
| NFR-012 | Reliability | Asynchronous dispatch tasks shall persist across worker restarts or process crashes using durable queue semantics or transactional outbox/recovery sweeps. | Zero stranded `READY` orders | Derived (`M4`) |
| NFR-013 | Reliability | Dispatch workers shall process duplicate message deliveries idempotently without creating duplicate offers or duplicate assignments. | Idempotent worker execution | Derived (`M4`) |
| NFR-014 | Reliability | Rider discovery retries when zero riders are available shall apply bounded backoff rather than tight CPU/database spin loops. | Backoff interval > 0 | Derived (`M4`) |
| NFR-015 | Reliability | External AI provider timeouts or outages shall trigger graceful deterministic fallback responses using verified order records. | Graceful degradation (`100%` non-hallucination) | Derived (`M7`, `BR-17`) |
| NFR-016 | Reliability | Transient tracking disconnect events shall allow clients to reconnect cleanly and immediately receive the latest authorized location and ETA state. | Reconnect state recovery | Derived (`M5`) |

## 4. Availability (`NFR-017`–`NFR-019`)

| ID | Category | Requirement Specification | Target Metric | Source / Classification |
|---|---|---|---|---|
| NFR-017 | Availability | Marking food `READY` shall remain decoupled from rider matching so temporary dispatch worker slowdowns do not cause HTTP timeouts on restaurant endpoints. | Non-blocking HTTP path | Confirmed (`M4`, `BR-06`) |
| NFR-018 | Availability | The deployed service shall expose lightweight liveness and readiness health endpoints for platform supervision. | Health endpoint `HTTP 200` when ready | Derived (`ENG`) |
| NFR-019 | Availability | Background scheduled sweeps (offer expiry, offline rider detection, orphaned dispatch recovery) shall run reliably without halting request handling. | Continuous background execution | Derived (`M3`, `M4`) |

## 5. Consistency & Zero-Violation Invariants (`NFR-020`–`NFR-026`)

All seven business invariants below enforce **strict zero-violation tolerance** (`0` permitted violations under concurrency):

| ID | Invariant | Requirement Specification | Permitted Violations | Source / Classification |
|---|---|---|---|---|
| NFR-020 | Single Active Assignment | Concurrent offer acceptances or worker retries shall never produce more than one active rider assignment for an order. | `0` | Confirmed (`M4`, `BR-07`) |
| NFR-021 | Rider Capacity Integrity | Concurrent offer acceptances by the same rider shall never cause active assignments to exceed maximum rider capacity. | `0` | Confirmed (`M4`, `BR-08`) |
| NFR-022 | Order Creation Idempotency | Concurrent or repeated order requests with the same customer-scoped idempotency key shall never create duplicate orders. | `0` | Confirmed (`M2`, `BR-13`) |
| NFR-023 | Payment Idempotency | Replayed or concurrent identical payment webhook notifications shall never apply duplicate payment confirmations or side effects. | `0` | Confirmed (`M6`, `BR-14`) |
| NFR-024 | Offer Expiry Enforcement | Acceptance requests arriving after an offer's 30-second TTL shall never succeed. | `0` | Confirmed (`M4`, `BR-09`, `BR-12`) |
| NFR-025 | Legal State Transitions | Out-of-order or unauthorized state mutations (including restaurant acceptance before payment or dispatch of cancelled orders) shall never be committed. | `0` | Confirmed (`M2`, `BR-03`, `BR-04`, `BR-18`) |
| NFR-026 | Exactly-Once Capacity Release | Delivery completion or pre-pickup cancellation retries shall never release rider capacity more than once or produce negative active capacity. | `0` | Confirmed (`M4`, `BR-15`) |

## 6. Security Requirements (`NFR-027`–`NFR-032`)

| ID | Category | Requirement Specification | Source / Classification |
|---|---|---|---|
| NFR-027 | Security | All protected endpoints shall enforce JWT signature, expiration, and role validation before executing business logic. | Confirmed (`M1`) |
| NFR-028 | Security | All customer, restaurant, and rider endpoints shall prevent Broken Object-Level Authorization (BOLA) by verifying resource ownership or assignment in addition to JWT role claims. | Confirmed (`M1`, `M5`, `BR-16`) |
| NFR-029 | Security | Payment webhook requests shall be authenticated strictly via HMAC-SHA256 payload signature verification and replay checks, never trusting unverified payloads. | Confirmed (`M6`) |
| NFR-030 | Security | Evaluation helper endpoints (`/api/eval/actors`) shall be gated by explicit environment configuration so they are disabled when evaluation mode is off. | Derived (`M1`, `ENG`) |
| NFR-031 | Security | Secrets, signing keys, database credentials, and AI provider keys shall be injected via environment variables/secret configuration and never committed to source control. | Derived (`ENG`) |
| NFR-032 | Security | All external API inputs and AI prompts shall undergo strict schema validation and sanitization against malformed payloads and injection vectors. | Derived (`M1`, `M7`) |

## 7. Maintainability (`NFR-033`–`NFR-035`)

| ID | Category | Requirement Specification | Source / Classification |
|---|---|---|---|
| NFR-033 | Maintainability | Codebase modules shall preserve clean separation between order lifecycle, payment verification, geospatial location, asynchronous dispatch, tracking, and AI support. | Derived (`ENG`) |
| NFR-034 | Maintainability | OpenAPI 3 specification and interactive documentation shall be maintained accurately and exposed at `/docs`. | Confirmed (`ENG`) |
| NFR-035 | Maintainability | Operational thresholds (5s heartbeat expectations, 60s offline cutoff, 30s offer TTL, 5 km search radius, default rider capacity) shall be externalized as typed configuration properties. | Derived (`ENG`) |

## 8. Observability (`NFR-036`–`NFR-038`)

| ID | Category | Requirement Specification | Source / Classification |
|---|---|---|---|
| NFR-036 | Observability | Logs shall emit structured entries containing request/order/rider/offer correlation identifiers to trace asynchronous dispatch and payment events end-to-end. | Derived (`ENG`) |
| NFR-037 | Observability | The system shall record operational metrics for API latency, location ingestion rate, dispatch latency (`READY` to offer), offer expiry/rejection counts, and assignment conflicts. | Derived (`ENG`) |
| NFR-038 | Observability | Rejected payment webhooks, AI provider failures, and stuck/orphaned dispatch sweeps shall emit warning/error logs for rapid diagnosis. | Derived (`M6`, `M7`, `ENG`) |

## 9. Testability (`NFR-039`–`NFR-040`)

| ID | Category | Requirement Specification | Source / Classification |
|---|---|---|---|
| NFR-039 | Testability | Core concurrency invariants (`NFR-020`, `NFR-021`, `NFR-022`, `NFR-023`, `NFR-026`) shall be verifiable through automated multi-threaded integration tests (`G1`). | Good-to-Have (`G1`) |
| NFR-040 | Testability | Dispatch, tracking, and ETA workflows shall support reproducible load simulation (`100` riders, `300` orders in `120s`) via deterministic simulator tooling (`G2`). | Good-to-Have (`G2`) |

## 10. Deployment Requirements (`NFR-041`–`NFR-042`)

| ID | Category | Requirement Specification | Source / Classification |
|---|---|---|---|
| NFR-041 | Deployment | The application and its backing services shall be packaged reproducibly (e.g., containerization / Docker Compose) for consistent local verification and live cloud deployment. | Confirmed (`ENG`) |
| NFR-042 | Deployment | The deployed public instance shall expose all required competition endpoints, live tracking, and `/docs` cleanly over HTTPS/HTTP as specified by the evaluation environment. | Confirmed (`ENG`) |

---

## 11. Summary of Proposed Targets vs. Confirmed Constraints

| Metric / Rule | Value | Status |
|---|---|---|
| Standard REST API latency | `P95 <= 300 ms` | **Proposed Target** |
| Location ingestion latency | `P95 <= 200 ms` | **Proposed Target** |
| `READY` to first offer latency | `P95 <= 2 s` (when eligible riders exist) | **Proposed Target** |
| Tracking propagation latency | `P95 <= 1 s` | **Proposed Target** |
| Offer expiration window | `30 seconds` | **Confirmed Competition Constraint** |
| Offline rider cutoff | `60 seconds` | **Confirmed Competition Constraint** |
| Rider location update interval | `5 seconds` (`>= 20 req/s` for 100 riders) | **Confirmed Competition Constraint** |
| Daily order volume | `50,000 orders/day` | **Confirmed Scale Context** |
| Evaluation workload | `300 orders in 120 seconds`, `>= 100 moving riders` | **Confirmed Evaluation Constraint** *(verify against original brief)* |

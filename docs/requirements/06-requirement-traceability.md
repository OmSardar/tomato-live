# Tomato Live — Requirement Traceability Matrix

> [!IMPORTANT]
> **Status Policy:** Completion of Phase 02 documentation establishes requirement traceability only. **No backend design (Phase 03–04), application implementation, automated testing, or live deployment has occurred yet.** Therefore, `Designed`, `Implemented`, `Tested`, and `Live Verified` remain `—` (Pending) across all rows.

## Status Legend

- `—` — Pending (not yet started)
- `WIP` — Work in progress
- `PASS` — Completed and verified with repository evidence
- `FAIL` — Verification failed
- `N/A` — Not applicable

## Traceability Matrix (`M1`–`M7`, `ENG`, `E1`–`E3`, `G1`–`G2`, `B1`–`B3`)

| Requirement ID | Module | Functional Requirement References | Non-Functional Requirement References | Acceptance Criteria References | Designed | Implemented | Tested | Live Verified |
|---|---|---|---|---|---|---|---|---|
| **M1** | Authentication & Authorization *(10 marks)* | FR-001 – FR-008, FR-069, FR-078, FR-088 | NFR-027, NFR-028, NFR-030, NFR-031, NFR-032 | AC-08, AC-10, AC-13, AC-15 | — | — | — | — |
| **M2** | Order Lifecycle & Idempotency *(15 marks)* | FR-009 – FR-025, FR-034 | NFR-001, NFR-008, NFR-022, NFR-025 | AC-01, AC-02, AC-12, AC-16 | — | — | — | — |
| **M3** | Rider Location Management *(10 marks)* | FR-038 – FR-046, FR-091, FR-093 | NFR-002, NFR-006, NFR-007, NFR-010, NFR-019 | AC-03, AC-07 | — | — | — | — |
| **M4** | Asynchronous Rider Dispatch *(20 marks)* | FR-047 – FR-067 | NFR-003, NFR-005, NFR-009, NFR-012, NFR-013, NFR-014, NFR-017, NFR-019, NFR-020, NFR-021, NFR-024, NFR-026 | AC-03, AC-04, AC-05, AC-06, AC-11, AC-12, AC-16 | — | — | — | — |
| **M5** | Live Tracking & ETA *(15 marks)* | FR-068 – FR-076 | NFR-004, NFR-016, NFR-028 | AC-08, AC-13 | — | — | — | — |
| **M6** | Payment Webhook Processing *(10 marks)* | FR-026 – FR-037 | NFR-023, NFR-029, NFR-038 | AC-02, AC-09, AC-14 | — | — | — | — |
| **M7** | AI-Powered Customer Support *(10 marks)* | FR-077 – FR-086 | NFR-015, NFR-028, NFR-032, NFR-038 | AC-10, AC-13 | — | — | — | — |
| **ENG** | Engineering, Testing, Deployment & Docs *(10 marks)* | FR-036, FR-086, FR-087 – FR-095 | NFR-011, NFR-018, NFR-031, NFR-033 – NFR-038, NFR-041, NFR-042 | AC-15 | — | — | — | — |
| **E1** | Evaluation Criterion E1 *(Needs Brief Verification)* | FR-087, FR-088 *(pending exact brief definition)* | NFR-009, NFR-010, NFR-030 | AC-15 | — | — | — | — |
| **E2** | Evaluation Criterion E2 *(Needs Brief Verification)* | FR-089, FR-094, FR-095 *(pending exact brief definition)* | NFR-034, NFR-041, NFR-042 | — | — | — | — | — |
| **E3** | Evaluation Criterion E3 *(Needs Brief Verification)* | FR-087, FR-097 *(pending exact brief definition)* | NFR-009, NFR-040 | — | — | — | — | — |
| **G1** | Dispatch Concurrency Integration Tests *(Good-to-Have)* | FR-096 | NFR-020, NFR-021, NFR-026, NFR-039 | AC-05, AC-06, AC-12 | — | — | — | — |
| **G2** | Order & Rider Simulator *(Good-to-Have)* | FR-097 | NFR-007, NFR-009, NFR-010, NFR-040 | — | — | — | — | — |
| **B1** | Order Batching *(Bonus — marking scheme unresolved)* | FR-098 | NFR-020, NFR-021 | AC-06 | — | — | — | — |
| **B2** | Surge-Aware Rider Assignment *(Bonus — marking scheme unresolved)* | FR-098 | NFR-020, NFR-021 | AC-03 | — | — | — | — |
| **B3** | Rate Limiting *(Bonus — marking scheme unresolved)* | FR-099 | NFR-011, NFR-032 | — | — | — | — | — |

## Notes on Unresolved Traceability Items

1. **`E1`–`E3` Definitions:** `E1`, `E2`, and `E3` appear in the Phase 02 traceability roadmap without a stored competition evaluation rubric in this repository. They are provisionally mapped to evaluation provisioning, OpenAPI/deployment readiness, and evaluation workload verification, and marked **Needs Brief Verification** so no competition requirement is invented.
2. **`B1`–`B3` Bonus Marking Scheme:** Whether `B1`, `B2`, and `B3` carry separate bonus weights, capped aggregate bonus points, or pass/fail evaluation criteria is **Unresolved** pending verification against the original competition brief.

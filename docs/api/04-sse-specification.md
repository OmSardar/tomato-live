# Tomato Live — Live Tracking SSE Specification

> **Status:** Phase 08 contract specification. **No Spring Boot `SseEmitter` endpoint exists yet** — runtime streaming is **PENDING** Phase 09+.

## 1. Endpoint Overview

- **Method & Path:** `GET /api/orders/{id}/track` (`API-09`)
- **Authorization:** `CUSTOMER` owning order `{id}` (`order.customer_id == JWT.actor_id`; `ADMIN` monitoring optional per ACM).
- **Token Transport:** `Authorization: Bearer <CUSTOMER_JWT>` **only** — **never** place JWTs in URL query strings (prevents leakage into proxy/server logs).
- **Browser Client Compatibility:** Native browser `EventSource` cannot send custom `Authorization` headers; browser apps must use `fetch()` with `ReadableStream` parsing (or `@microsoft/fetch-event-source`).

### Request & Response Headers
```http
GET /api/orders/{id}/track HTTP/1.1
Authorization: Bearer <CUSTOMER_JWT>
Accept: text/event-stream
```
```http
HTTP/1.1 200 OK
Content-Type: text/event-stream
Cache-Control: no-cache
X-Accel-Buffering: no
```

Pre-stream auth/ownership/not-found errors return normal JSON `ApiError` (`401`, `403`, `404`).

---

## 2. Wire Format, Event IDs & Heartbeats

```text
event: rider_location
id: 103
data: {"order_id":"...","rider_id":"...","lat":22.5726,"lng":88.3639,"eta_seconds":480,"updated_at":"2026-12-24T10:30:00Z"}

```

- **Event ID (`id:`):** Monotonically increasing in-memory per-connection/per-order sequence number (`long`) aiding client deduplication during subscribe-then-snapshot handoff.
- **No durable `Last-Event-ID` replay guarantee:** Because no durable SSE event log exists in the MVP (`ADR-006`), reconnecting clients **always** receive a fresh authoritative **`snapshot`** hydrated from PostgreSQL + Redis rather than replaying missed historical frames.
- **Heartbeat:** Server sends comment line `: keep-alive\n\n` every `15–30 seconds` to detect dead sockets and keep reverse proxies alive.
- **Unit conventions:** `eta_seconds` is non-negative integer seconds (`null` when unassigned or no fresh location exists); coordinates are decimal WGS84 within Redis GEO range.

---

## 3. Event Types (All 8 Proposed Events)

| Event Name | Emission Condition | Terminal? | Key / Nullable Fields |
|---|---|---|---|
| `snapshot` | Immediately after authorized SSE subscribe (subscribe-then-snapshot sync) | No | `order_id`, `status`, `rider_id` *(null if unassigned)*, `lat`/`lng`/`eta_seconds` *(null if unassigned or stale)*, `rider_online` *(null if unassigned)*, `updated_at` |
| `order_status` | After PG commit on non-terminal lifecycle transition (`ACCEPTED`, `READY`, `PICKED_UP`) | No | `order_id`, `status`, `updated_at` |
| `rider_assigned` | After PG commit when offer accepted & assignment created | No | `order_id`, `rider_id`, `status` (`"READY"`), `eta_seconds` *(nullable)*, `assigned_at` |
| `rider_location` | On fresh 5 s Redis location update for rider actively assigned to order | No | `order_id`, `rider_id`, `lat`, `lng`, `eta_seconds` *(nullable)*, `updated_at` |
| `eta_updated` | Emitted alongside/after location or status change when ETA recomputed | No | `order_id`, `eta_seconds` *(nullable)*, `updated_at` |
| `rider_offline` | Active assigned rider's `last_seen` age reaches `>= 60 s` | No | `order_id`, `rider_id`, `last_seen_at`, `message` |
| `delivered` | After PG commit when order transitions to `DELIVERED` | **Yes** | `order_id`, `status` (`"DELIVERED"`), `delivered_at` |
| `cancelled` | After PG commit when order transitions to `CANCELLED` | **Yes** | `order_id`, `status` (`"CANCELLED"`), `cancelled_at` |

### JSON Payload Examples

```json
// event: snapshot (unassigned order)
{"order_id":"<order-uuid>","status":"READY","rider_id":null,"lat":null,"lng":null,"eta_seconds":null,"rider_online":null,"updated_at":"2026-12-24T10:28:00Z"}

// event: order_status
{"order_id":"<order-uuid>","status":"PICKED_UP","updated_at":"2026-12-24T10:29:30Z"}

// event: rider_assigned
{"order_id":"<order-uuid>","rider_id":"<rider-uuid>","status":"READY","eta_seconds":600,"assigned_at":"2026-12-24T10:28:12Z"}

// event: rider_location
{"order_id":"<order-uuid>","rider_id":"<rider-uuid>","lat":22.5726,"lng":88.3639,"eta_seconds":480,"updated_at":"2026-12-24T10:30:00Z"}

// event: eta_updated
{"order_id":"<order-uuid>","eta_seconds":420,"updated_at":"2026-12-24T10:30:05Z"}

// event: rider_offline
{"order_id":"<order-uuid>","rider_id":"<rider-uuid>","last_seen_at":"2026-12-24T10:30:00Z","message":"Rider location has not updated for at least 60 seconds."}

// event: delivered (closes stream)
{"order_id":"<order-uuid>","status":"DELIVERED","delivered_at":"2026-12-24T10:38:00Z"}

// event: cancelled (closes stream)
{"order_id":"<order-uuid>","status":"CANCELLED","cancelled_at":"2026-12-24T10:27:00Z"}
```

---

## 4. Ordering, Resource Safety & Lifecycle Rules

1. **No DB connections pinned:** Authorization and initial snapshot read execute in short read-only calls and close **before** streaming proceeds.
2. **Subscribe-then-snapshot ordering:** Emitter registers in `SseConnectionRegistry` *before* fetching the snapshot; concurrent events arriving mid-fetch are buffered briefly and deduplicated by sequence/timestamp after `snapshot` sends.
3. **Slow-client protection:** Bounded send buffer / non-blocking drop policy; failing `IOException` removes the dead emitter immediately (never blocks dispatch or location threads!).
4. **Terminal event closure:** `delivered` and `cancelled` emit **once** (no duplicate `order_status` event simultaneously, per LLD Section 17), then call `emitter.complete()` and remove from registry.
5. **Privacy (`BR-16`):** Customers never receive coordinates for unassigned or unrelated riders.
6. **Proxy cap handling:** If hosted on Railway (`15 min` max HTTP request duration), clients must auto-reconnect with Bearer auth to restore `snapshot` for `20 min` deliveries (`ADR-006`).

---

## 5. Manual Windows Verification *(PENDING Implementation)*

Open the SSE stream **before** sending movement/status updates in a separate terminal:

```powershell
curl.exe -N `
  -H "Authorization: Bearer $customerToken" `
  -H "Accept: text/event-stream" `
  "$baseUrl/api/orders/$orderId/track"
```

*Do not run this blocking stream inside a sequential Postman Collection Runner — invoke it manually in a separate tab/terminal.*

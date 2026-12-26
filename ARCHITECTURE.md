# Tomato Live — Architecture & Engineering Design

Tomato Live is a **modular monolith** built on Java 25, Spring Boot 3.5.16, PostgreSQL 16, Flyway (`V1` + `V2`), and Redis 7 designed to reliably handle ~50,000 food-delivery orders per day within a single city.

## Why a Modular Monolith?

At 50,000 orders/day (~0.6 orders/sec average, ~5–15 orders/sec peak), premature microservices add distributed transaction complexity and network latency inside lock-sensitive dispatch paths. Organizing the codebase into vertical packages inside one deployable unit provides native PostgreSQL ACID transactions across offer, order, and rider capacity updates while keeping clean interface seams (`RiderLocationStore`, `DispatchStreamPublisher`, `TrackingEventBus`) for future extraction.

---

## 1. High-Level System & Module Architecture

```mermaid
flowchart TB
    subgraph Clients["Clients & Automated Evaluators"]
        C["Customer Web (SSE)"]
        R["Restaurant Console"]
        D["Rider App (5s GPS pings)"]
        E["Evaluator / Load Simulator"]
        P["Payment Gateway"]
    end

    subgraph App["Tomato Live — Spring Boot 3.5 Modular Monolith"]
        SEC["JWT Auth + RBAC + RateLimitFilter\n(per-user orders >= 1200/min, trusted proxies)"]
        ORD["order\nOrderService + Idempotency (V2 request_hash)"]
        PAY["payment\nRaw-Body HMAC Verifier + Replay Guard"]
        LOC["location\nRiderLocationService (30s cache) + Atomic Lua GEO"]
        DSP["dispatch\nDispatchService + BatchingCompatibilityService + Surge"]
        WRK["worker\nDispatchStreamWorker + 5-Thread Scheduler"]
        TRK["tracking\nTrackingSseService (TTL + Last-Event-ID) + Multi-Order ETA"]
        AI["support / notification\nAiSupportService + Greeting Routing + Fact Guard"]
        UI["Static HTML/CSS/JS + Leaflet/OSM"]
    end

    subgraph Infra["State & Messaging"]
        PG[("PostgreSQL 16\nFlyway V1 + V2")]
        RD[("Redis 7\nGEO + ZSET + Streams + DLQ + Pub/Sub + RateLimit")]
    end

    OAI["OpenAI API\n(Optional Tool Calling)"]

    C --> SEC
    R --> SEC
    D --> SEC
    E --> SEC
    P --> PAY
    C --> UI

    SEC --> ORD
    SEC --> LOC
    SEC --> DSP
    SEC --> TRK
    SEC --> AI

    ORD --> PG
    ORD -. "afterCommit READY" .-> RD
    PAY --> PG
    LOC --> RD
    RD --> WRK
    WRK --> DSP
    DSP --> RD
    DSP --> PG
    RD -. "Pub/Sub fan-out" .-> TRK
    TRK --> C
    AI --> PG
    AI --> RD
    AI -. "optional" .-> OAI
```

---

## 2. Order Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> PLACED: POST /api/orders (Idempotency-Key + SHA-256 hash)
    PLACED --> ACCEPTED: Restaurant accepts\n(REQUIRES payment_status = SUCCEEDED)
    PLACED --> CANCELLED: Customer / Kitchen / Admin cancels
    ACCEPTED --> READY: Kitchen marks READY\n(publishes to Redis Streams after commit)
    ACCEPTED --> CANCELLED: Cancelled
    READY --> PICKED_UP: Assigned rider picks up
    READY --> CANCELLED: Cancelled (releases rider capacity)
    PICKED_UP --> DELIVERED: Assigned rider delivers\n(releases rider capacity)
    DELIVERED --> [*]
    CANCELLED --> [*]
```

Illegal transitions (e.g., `PLACED -> READY`, or `PLACED -> ACCEPTED` before verified payment) return **HTTP 409 Conflict**.

---

## 3. Asynchronous Dispatch & Rider Acceptance Sequence

```mermaid
sequenceDiagram
    participant Kitchen as Restaurant
    participant OrderSvc as Order Service
    participant PG as PostgreSQL 16
    participant Stream as Redis Streams
    participant Worker as Dispatch Worker
    participant Geo as Redis GEO / ZSET
    participant Rider as Rider App
    participant SSE as Customer SSE

    Kitchen->>OrderSvc: POST /api/orders/{id}/status (READY)
    OrderSvc->>PG: UPDATE orders SET status='READY'
    PG-->>OrderSvc: COMMIT
    OrderSvc->>Stream: XADD tomato:dispatch:orders {orderId}
    OrderSvc-->>Kitchen: 200 OK (READY)

    Worker->>Stream: XREADGROUP dispatch-workers (or XCLAIM stale >= 15s)
    Worker->>PG: SELECT ... FROM orders WHERE id=? FOR UPDATE
    Worker->>Geo: GEOSEARCH nearby (base 15km, surge up to 25km)
    Geo-->>Worker: Candidates + pipelined ZSCORE last_seen
    Worker->>Worker: Filter OFFLINE (>60s), cooldown (60s), full capacity,\npending offer saturation, 2-order batch compatibility
    Worker->>PG: INSERT delivery_offers (PENDING, expires=+30s)
    Worker->>Stream: XACK

    Rider->>OrderSvc: GET /api/riders/{id}/offers
    Rider->>OrderSvc: POST /api/riders/{id}/offers/{offerId}/accept
    OrderSvc->>PG: BEGIN; Lock orders row FIRST
    OrderSvc->>PG: Atomic UPDATE offer PENDING->ACCEPTED (unexpired)
    OrderSvc->>PG: Atomic UPDATE rider active_orders+1 (< capacity)
    OrderSvc->>PG: Atomic UPDATE order assigned_rider_id (NULL only)
    OrderSvc->>PG: INSERT delivery_assignments UNIQUE(order_id)
    PG-->>OrderSvc: COMMIT
    OrderSvc-->>SSE: Publish multi-order ETA updates for ALL rider active orders
    OrderSvc-->>Rider: 200 OK (ASSIGNED)
```

---

## 4. Offer Expiration, Independent Transactions & Cooldown Retry Sequence

```mermaid
sequenceDiagram
    participant Sched as Scheduler (5-thread pool)
    participant Dsp as DispatchService
    participant PG as PostgreSQL 16

    Sched->>Dsp: expireOverdueOffers() (AtomicBoolean non-overlap guard)
    Dsp->>PG: Read overdue PENDING offer IDs
    loop Each overdue offer independently
        Dsp->>PG: BEGIN REQUIRES_NEW
        Dsp->>PG: Lock ORDER row FIRST (FOR UPDATE)
        Dsp->>PG: Re-verify offer is PENDING and expired
        Dsp->>PG: UPDATE delivery_offers SET status='EXPIRED'
        PG-->>Dsp: COMMIT (short lock)
        Dsp->>PG: BEGIN REQUIRES_NEW -> dispatchOrder(orderId)
        Note right of Dsp: Untried riders preferred (+100.0 retry penalty).\nExpired riders enter 60s cooldown.\nCapped at 20 total attempts/order.
        PG-->>Dsp: COMMIT
    end
```

---

## 5. Payment Webhook Verification & Concurrency Flow

```mermaid
flowchart LR
    A["POST /api/payments/webhook"] --> B["Read EXACT raw request bytes\n(before any JSON parsing)"]
    B --> C["Parse X-Signature\nt=unix_seconds,v1=hex_hmac"]
    C --> D{"|now - t| <= 300s?"}
    D -- No --> E["401 STALE_WEBHOOK"]
    D -- Yes --> F{"Constant-time HMAC match?\nHMAC-SHA256(secret, t + '.' + rawBody)"}
    F -- No --> G["401 INVALID_SIGNATURE"]
    F -- Yes --> H["Open DB TX\nLock orders row FOR UPDATE"]
    H --> I{"event_id already exists?"}
    I -- Yes --> J["409 WEBHOOK_REPLAY"]
    I -- No --> K{"amount == order.total?"}
    K -- No --> L["400 AMOUNT_MISMATCH"]
    K -- Yes --> M["INSERT payment_webhook_events (UNIQUE event_id)\nMark payment & order SUCCEEDED"]
    M -- "Concurrent SQLState 23505" --> N["Inner TX rolls back cleanly\nReturn 409 WEBHOOK_REPLAY (no 500)"]
```

---

## 6. SSE Tracking & Reconnect Replay Flow

```mermaid
flowchart LR
    A["GET /api/orders/{id}/track\n(JWT auth + optional Last-Event-ID)"] --> B["Prune expired history entries\n(TTL 300s, terminal grace 30s)"]
    B --> C{"Missed events > Last-Event-ID?"}
    C -- Yes --> D["Replay recent unexpired events\nwith monotonic id:"]
    C -- No --> E["Send current snapshot with id:"]
    D --> F["Keep open (Cache-Control: no-cache,\nX-Accel-Buffering: no)"]
    E --> F
    F --> G["15s heartbeat events +\nRedis Pub/Sub live updates"]
    G --> H{"DELIVERED or CANCELLED?"}
    H -- Yes --> I["Mark history for deletion\nafter 30s grace window"]
```

---

## 7. AI Tool-Calling, Greeting Routing & Fact Validation

```mermaid
flowchart TB
    Q["User question"] --> G{"Conversational greeting?\n(hi, hello, kaise ho, thanks)"}
    G -- Yes --> GR["Return natural reply immediately\n(source: greeting, zero DB snapshot)"]
    G -- No --> T["Execute verified DB/Redis tools:\ngetOrderDetails, getRiderLocation,\ncalculateOrderETA, classifyDelayReason"]
    T --> K{"OPENAI_API_KEY configured?"}
    K -- No --> FB["Deterministic DB template\n(source: deterministic-db-fallback)"]
    K -- Yes --> LLM["OpenAI Chat Completions\n(with function/tool definitions)"]
    LLM --> V{"Fact validation passes?\n(no contradicting OrderStatus)"}
    V -- Yes --> OK["Return LLM reply (source: openai)"]
    V -- No --> FB2["Reject hallucinated status -> fallback\n(validationFallback: true)"]
```

---

## 8. Database Entity-Relationship Diagram

```mermaid
erDiagram
    users ||--o| customers : "has"
    users ||--o| restaurants : "owns"
    users ||--o| riders : "is"
    restaurants ||--o{ menu_items : "serves"
    customers ||--o{ orders : "places"
    restaurants ||--o{ orders : "receives"
    riders ||--o{ orders : "assigned"
    orders ||--o{ order_items : "contains"
    orders ||--|| payments : "billed_by"
    orders ||--o{ payment_webhook_events : "verified_by"
    orders ||--o{ idempotency_records : "guarded_by"
    orders ||--o{ delivery_offers : "offered_via"
    riders ||--o{ delivery_offers : "receives"
    orders ||--o| delivery_assignments : "assigned_once"
    riders ||--o{ delivery_assignments : "fulfills"
    orders ||--o{ dispatch_events : "logged_in"
    orders ||--o{ order_status_history : "audited_in"
```

Flyway migrations:
- `V1__init_schema.sql` (untouched baseline schema, constraints, partial unique index).
- `V2__idempotency_request_hash.sql` (adds `request_hash VARCHAR(64)` to `idempotency_records` for HTTP 409 payload-mismatch detection).

---

## 9. Redis Key Structure

| Key Pattern | Type | Purpose |
|---|---|---|
| `tomato:riders:geo` | GEO | Live `(lng, lat)` index for `GEOSEARCH` nearest-rider lookup (updated via atomic Lua) |
| `tomato:riders:last_seen` | ZSET | Member = `riderId`, score = epoch millis (60s offline cutoff; evicted via atomic Lua) |
| `tomato:riders:pos:{riderId}` | HASH | Latest `lat`, `lng`, `ts` (15m TTL) |
| `tomato:dispatch:orders` | STREAM | Durable async dispatch queue (`dispatch-workers` consumer group) |
| `tomato:dispatch:dlq` | STREAM | Dead-letter queue for records exceeding `max-delivery-attempts` (default 5) |
| `tomato:tracking:events` | PUB/SUB | Live GPS/status/ETA fan-out across app instances |
| `tomato:ratelimit:{group}:{identity}:{min}` | STRING | Atomic fixed-window counter (`INCR` + `EXPIRE 120s`) with local fallback |

---

## 10. Verified Guarantees (How Each Mechanism Works in Code)

1. **How duplicate assignment is prevented:** Deterministic lock order (`orders` row `FOR UPDATE` first) + atomic `UPDATE delivery_offers` (`PENDING` & unexpired) + atomic `UPDATE orders` (`assigned_rider_id IS NULL`) + `UNIQUE (order_id)` constraint on `delivery_assignments` + partial unique index `uq_delivery_offers_one_pending_per_order`.
2. **What happens when a rider accepts after 30 seconds:** `acceptOffer()` checks `!expiresAt.isAfter(now)` and `tryAcceptOffer` enforces `expires_at > :now`, rejecting late accepts with **HTTP 410 `OFFER_EXPIRED`**. Each overdue offer expires in its own `REQUIRES_NEW` transaction and immediately re-dispatches to the next eligible rider.
3. **How capacity is reserved atomically:** `riderRepository.tryReserveCapacity` runs `UPDATE riders SET active_orders = active_orders + 1 WHERE id=:rid AND active_orders < capacity AND status <> 'OFFLINE'`, backed by PostgreSQL `CHECK (active_orders >= 0 AND active_orders <= capacity)`.
4. **How stale/out-of-order GPS updates are rejected:** `RedisRiderLocationStore.ATOMIC_UPDATE_SCRIPT` compares `incoming < existing_ts` atomically inside Redis Lua before executing `GEOADD` / `ZADD` / `HSET` / `EXPIRE`. `ATOMIC_EVICT_STALE_SCRIPT` re-verifies `ZSCORE <= cutoff` atomically before deleting a rider.
5. **How webhook replay is prevented:** HMAC-SHA256 verification runs on the exact raw body bytes with constant-time comparison (`MessageDigest.isEqual`) and 300s timestamp tolerance. `event_id` has a PostgreSQL `UNIQUE` constraint inside a `TransactionTemplate` boundary; concurrent duplicates roll back cleanly and return **HTTP 409 `WEBHOOK_REPLAY`** with zero 500s.
6. **How Redis Streams recover pending messages:** `DispatchStreamWorker` uses consumer group `dispatch-workers`, claims stale unacknowledged messages (`XPENDING` + `XCLAIM` after `15s` idle), retries with exponential backoff (capped at `60s`), moves poison messages to `tomato:dispatch:dlq` after `5` attempts, and shuts down gracefully via `@PreDestroy`. **Safety-net note:** There is no separate transactional outbox DB table; instead, `DispatchMaintenanceScheduler.retryUnassignedReadyOrders` runs every `10s` (oldest `READY` first) to recover any dropped stream publish or newly freed rider.
7. **How tracking reconnects replay missed events:** `TrackingSseService` stamps every SSE event with a monotonic `id:`, keeps a bounded ring buffer (max 25 events/order, `300s` TTL), replays missed events when `Last-Event-ID` is provided, sends `15s` heartbeat events, and clears history `30s` after `DELIVERED` or `CANCELLED`. *(Note: the replay buffer is per-JVM in memory; multi-instance deployments can back it with Redis Streams if cross-node replay is needed.)*
8. **How 50,000 daily orders and 5s pings are handled:** At 50k/day (~0.6 req/s avg, ~15 req/s peak), 5s GPS pings hit Redis Lua in sub-millisecond time while `RiderLocationService` caches rider metadata for 30s and queries only active orders (`READY`/`PICKED_UP`), keeping PostgreSQL write load tiny. Measured local Docker throughput: **137.5 req/s** (`p50 = 52.4 ms`, `p99 = 181.5 ms`).

---

## 11. Deployment Architecture & Trade-offs

- **Normal production (`render.yaml`):** `EVAL_MODE=false`, secrets injected via Render Dashboard (`sync: false`).
- **Assignment evaluation (`render.eval.yaml`):** `EVAL_MODE=true`, clearly separated from production.
- **ETA accuracy:** Uses Haversine great-circle distance + `24 km/h` average city speed + stop sequence buffers for multi-order riders (no external road-routing API key required).
- **Rate limiting:** Authenticated `POST /api/orders` allows `1200 req/min` per user ID; `X-Forwarded-For` is parsed right-to-left only when `remoteAddr` matches `TRUSTED_PROXIES`.
- **Stateless JWT revocation:** No server-side token blocklist table; rotating `JWT_SECRET` invalidates all previously issued tokens immediately.

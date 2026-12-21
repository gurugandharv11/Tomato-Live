# Tomato Live — Architecture & Engineering Design

Tomato Live is a **modular monolith** built on Java 25, Spring Boot 3.5, PostgreSQL 16, and Redis 7 designed to reliably handle ~50,000 food-delivery orders per day within a single city.

## Why a Modular Monolith?

Premature microservices add distributed transaction overhead, network hops inside latency-sensitive dispatch loops, duplicate deployment pipelines, and harder evaluator setup—without solving a real bottleneck at 50k orders/day (~0.6 orders/sec average, ~5–15 orders/sec peak).

By organizing the codebase into clean vertical modules (`auth`, `customer`, `restaurant`, `rider`, `order`, `payment`, `location`, `dispatch`, `tracking`, `support`, `evaluation`, `worker`, `notification`) inside one deployable unit:
- **ACID guarantees are native**: order assignment, offer state transition, and rider capacity reservation commit inside one PostgreSQL transaction.
- **Zero network hops** between domain boundaries during lock-protected operations.
- **Clean extraction seams**: `RiderLocationStore`, `DispatchStreamPublisher`, and `TrackingEventBus` are already interface-backed, so `dispatch` or `tracking` can be extracted into separate services later if city scale grows 10–50x.

---

## 1. System Architecture

```mermaid
flowchart TB
    subgraph Clients["Clients & Automated Evaluators"]
        C["Customer Web / Mobile"]
        R["Restaurant Console"]
        D["Rider App (5s GPS pings)"]
        E["Evaluator / Load Simulator"]
        P["Payment Gateway"]
    end

    subgraph App["Tomato Live — Spring Boot 3.5 Modular Monolith"]
        SEC["JWT Auth + RBAC + RateLimitFilter"]
        ORD["Order Service & State Machine"]
        PAY["Raw-Body HMAC Webhook Verifier"]
        LOC["Rider Location Service"]
        DSP["Dispatch Engine (Surge + Batching)"]
        WRK["Redis Streams Worker & Scheduler"]
        TRK["SSE Tracking Service & ETA"]
        AI["AI Support (OpenAI Tools + DB Fallback)"]
        UI["Static 3D Smooth-Scroll Console"]
    end

    subgraph Infra["State & Messaging"]
        PG[("PostgreSQL 16\nFlyway Schema + ACID Locks")]
        RD[("Redis 7\nGEO + ZSET + Streams + Pub/Sub")]
    end

    OAI["OpenAI API\n(Tool / Function Calling)"]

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
    [*] --> PLACED: POST /api/orders (Idempotency-Key)
    PLACED --> ACCEPTED: Restaurant accepts\n(REQUIRES payment_status = SUCCEEDED)
    PLACED --> CANCELLED: Customer / Kitchen cancels
    ACCEPTED --> READY: Kitchen marks READY\n(publishes to Redis Streams)
    ACCEPTED --> CANCELLED: Cancelled
    READY --> PICKED_UP: Assigned rider picks up
    READY --> CANCELLED: Cancelled (releases rider capacity)
    PICKED_UP --> DELIVERED: Assigned rider delivers\n(releases rider capacity)
    DELIVERED --> [*]
    CANCELLED --> [*]
```

Illegal transitions (such as `PLACED -> DELIVERED` or `PLACED -> ACCEPTED` before verified payment) are rejected with `409 Conflict`.

---

## 3. Asynchronous Dispatch Sequence

```mermaid
sequenceDiagram
    participant Kitchen as Restaurant
    participant OrderSvc as Order Service
    participant PG as PostgreSQL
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

    Worker->>Stream: XREADGROUP dispatch-workers
    Worker->>PG: SELECT ... FROM orders WHERE id=? FOR UPDATE
    Worker->>Geo: GEOSEARCH nearby riders (<=15km)
    Geo-->>Worker: Sorted candidate riders
    Worker->>Worker: Exclude OFFLINE (>60s), exhausted, full capacity\nScore distance + 2-order batching + surge
    Worker->>PG: INSERT delivery_offers (PENDING, expires=+30s)
    Worker->>Stream: XACK

    Rider->>OrderSvc: GET /api/riders/{id}/offers
    Rider->>OrderSvc: POST /api/riders/{id}/offers/{offerId}/accept
    OrderSvc->>PG: BEGIN; Lock orders row
    OrderSvc->>PG: Atomic UPDATE offer PENDING->ACCEPTED (unexpired)
    OrderSvc->>PG: Atomic UPDATE rider active_orders+1 (< capacity)
    OrderSvc->>PG: Atomic UPDATE order assigned_rider_id (NULL only)
    OrderSvc->>PG: INSERT delivery_assignments UNIQUE(order_id)
    PG-->>OrderSvc: COMMIT
    OrderSvc-->>SSE: Publish tracking event (Redis Pub/Sub)
    OrderSvc-->>Rider: 200 OK (ASSIGNED)
```

---

## 4. Payment Webhook Verification Flow

```mermaid
flowchart LR
    A["Incoming POST /api/payments/webhook"] --> B["Read EXACT raw request bytes\n(no JSON re-serialization)"]
    B --> C["Parse X-Signature\nt=unix_seconds,v1=hex_hmac"]
    C --> D{"|now - t| <= 300s?"}
    D -- No --> E["401 STALE_WEBHOOK"]
    D -- Yes --> F{"Constant-time HMAC match?\nHMAC-SHA256(secret, t + '.' + rawBody)"}
    F -- No --> G["401 INVALID_SIGNATURE"]
    F -- Yes --> H{"event_id already in\npayment_webhook_events?"}
    H -- Yes --> I["409 WEBHOOK_REPLAY"]
    H -- No --> J{"data.amount ==\nserver order.total?"}
    J -- No --> K["400 AMOUNT_MISMATCH"]
    J -- Yes --> L["INSERT webhook event (UNIQUE)\nMark payment & order SUCCEEDED"]
```

---

## 5. Database Entity-Relationship Diagram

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

---

## 6. Redis GEO & Queue Strategy

| Key Pattern | Type | Purpose | Write Frequency |
|---|---|---|---|
| `tomato:riders:geo` | GEO | Live `(lng, lat)` index for `GEOSEARCH` nearest-rider lookup | Every 5s per active rider |
| `tomato:riders:last_seen` | ZSET | Member=`riderId`, score=epoch millis for 60s offline eviction | Every 5s per active rider |
| `tomato:riders:pos:{riderId}` | HASH | Latest `lat`, `lng`, `ts` (15m TTL) for tracking/AI lookups | Every 5s per active rider |
| `tomato:dispatch:orders` | STREAM | Durable async queue consumed by `dispatch-workers` group | Once per `READY` order |
| `tomato:tracking:events` | PUB/SUB | Fan-out of live GPS/status/ETA updates to SSE subscribers | On GPS ping or status change |

**Why not write every 5-second ping to PostgreSQL?**
At 1,000 active riders pinging every 5 seconds, that's 200 writes/sec of ephemeral coordinates generating massive WAL and autovacuum churn. Redis handles this in memory in sub-millisecond time; PostgreSQL is only updated when a rider transitions `OFFLINE -> ONLINE` or `ONLINE -> OFFLINE`.

---

## 7. Multi-Layer Concurrency Control Strategy

Application-level checks alone fail under race conditions. Tomato Live enforces correctness with **five defense-in-depth layers**:

1. **Deterministic row-level lock**: Both `dispatchOrder` and `acceptOffer` acquire `SELECT ... FOR UPDATE` on `orders` first, eliminating deadlocks and serializing concurrent actions on the same order.
2. **Atomic conditional offer update**: `UPDATE delivery_offers SET status='ACCEPTED' WHERE id=:id AND rider_id=:rid AND status='PENDING' AND expires_at > :now`.
3. **Atomic conditional capacity reservation**: `UPDATE riders SET active_orders = active_orders + 1 WHERE id=:rid AND active_orders < capacity AND status <> 'OFFLINE'`.
4. **Atomic conditional order assignment**: `UPDATE orders SET assigned_rider_id=:rid WHERE id=:oid AND status='READY' AND assigned_rider_id IS NULL`.
5. **Hard PostgreSQL constraints**:
   - `UNIQUE (order_id)` on `delivery_assignments`
   - Partial unique index `uq_delivery_offers_one_pending_per_order ON delivery_offers(order_id) WHERE status = 'PENDING'`
   - `CHECK (active_orders >= 0 AND active_orders <= capacity)` on `riders`
   - `UNIQUE (customer_id, idempotency_key)` on `orders` and `idempotency_records`
   - `UNIQUE (event_id)` on `payment_webhook_events`

---

## 8. Trade-offs & Scaling Considerations

- **Fixed-window rate limiting** in `RateLimitFilter` is lightweight and zero-dependency; for multi-instance horizontal scaling, migrate buckets to Redis Lua token-bucket scripts.
- **ETA calculation** uses Haversine great-circle distance with city average speed (`24 km/h`) and stage prep buffers. It never fabricates live GPS coordinates when unavailable; integrating a routing API (OSRM/Google Routes) can refine road-network ETAs later.
- **SSE fan-out** uses Redis Pub/Sub so multiple API instances automatically push updates to whichever instance holds a customer's open SSE connection.
- **Partitioning path**: At 50k orders/day (~18M orders/year), partitioning `order_status_history` and `dispatch_events` by month keeps B-tree indexes compact.

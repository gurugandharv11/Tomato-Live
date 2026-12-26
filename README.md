# Tomato Live

Real-time food-delivery order dispatch and live-tracking backend built with **Java 25, Spring Boot 3.5, PostgreSQL 16, Flyway, Redis 7, Redis GEO, Redis Streams, JWT, SSE, and OpenAI tool calling**.

![Java 25](https://img.shields.io/badge/Java-25-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.16-brightgreen)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-blue)
![Redis](https://img.shields.io/badge/Redis-7-red)
![Docker](https://img.shields.io/badge/Docker-Ready-2496ED)

### Quick Links
- **Live Application:** https://tomato-live-4.onrender.com/
- **Swagger / OpenAPI Docs:** https://tomato-live-4.onrender.com/docs
- **GitHub Repository:** https://github.com/gurugandharv11/Tomato-Live
- **Architecture Deep Dive:** [ARCHITECTURE.md](ARCHITECTURE.md)

---

## Project Overview & Problem Statement

Food delivery platforms serving ~50,000 orders/day in a single city must solve three hard backend problems simultaneously:
1. **Concurrency correctness:** never assign one order to two riders, never exceed a rider's capacity, and never accept expired offers under simultaneous traffic.
2. **Write amplification:** ingest 5-second rider GPS pings without overwhelming PostgreSQL.
3. **Security & verifiability:** enforce strict role ownership, raw-body HMAC-SHA256 payment webhooks, idempotent order creation, and database-grounded AI support answers.

## Key Engineering Highlights

- **Strict single-assignment dispatch:** deterministic `ORDER -> OFFER` row locking (`FOR UPDATE`), atomic conditional SQL updates, `UNIQUE(order_id)` assignment guard, partial unique pending-offer index, and `CHECK (active_orders <= capacity)`.
- **Resilient Redis Streams worker:** consumer group (`dispatch-workers`), `XPENDING`/`XCLAIM` recovery, exponential backoff (capped 60s), Dead-Letter Queue (`tomato:dispatch:dlq`), graceful shutdown, expired-rider cooldown retries (60s, untried preference, max-attempt cap), and oldest-first `READY` safety-net sweeps.
- **Atomic Redis Lua location store:** out-of-order GPS drop and atomic stale-rider eviction (`> 60s` offline), 30s rider metadata cache, pipelined `ZSCORE`, active-orders-only lookup.
- **Real 2-order batching & surge-aware dispatch:** route-compatibility check (`<= 2.0 km` pickup, `<= 3.5 km` drop or `<= 60°` heading, `<= 8 min` added delay) and dynamic surge radius widening (capped at `25 km`) with oldest-order priority.
- **PostgreSQL-safe idempotency & webhooks:** Flyway `V2__idempotency_request_hash.sql` adds SHA-256 payload hashing (same key + different payload -> **HTTP 409**); both order creation and payment webhooks isolate DB inserts inside `TransactionTemplate` so concurrent `SQLState 23505` conflicts never return HTTP 500.
- **Security:** public `ADMIN` registration rejected with **HTTP 403** (`CUSTOMER`, `RESTAURANT`, `RIDER` allowed), per-user order rate limiting (`1200 req/min`), trusted reverse-proxy CIDR parsing for `X-Forwarded-For`, raw-body constant-time HMAC-SHA256 webhooks.
- **Observability:** Prometheus endpoint (`/actuator/prometheus`, JWT-protected), Grafana dashboard ([`monitoring/grafana-dashboard.json`](monitoring/grafana-dashboard.json)), live system-health & DLQ APIs, and Apple-font plain HTML/CSS/JS + Leaflet/OpenStreetMap UI (no emojis, no Google Maps API key required).

---

## Screenshots

> Genuine screenshots from the running application (stored in `docs/screenshots/`). Capture locally from `http://localhost:8080` after signing in as `admin@tomato.live` (`dev` profile only). Never commit JWTs, passwords, or secrets in screenshots.

![Command Center](docs/screenshots/01-command-center.png)
![Live Dispatch Map](docs/screenshots/02-live-dispatch-map.png)
![Order Tracking](docs/screenshots/03-order-tracking.png)
![API Playground](docs/screenshots/04-api-playground.png)

---

## Feature Matrix (M1–M7, Good-to-Have, Bonus)

| ID | Requirement | Status | Verification Evidence |
|---|---|---|---|
| **M1** | Auth & Roles (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`, JWT, validation, uniform errors; public `ADMIN` signup blocked 403) | **VERIFIED PASS** | `AuthRegistrationSecurityTest` (2/2), `TomatoLiveIntegrationTest` |
| **M2** | Order state machine (`PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`), payment gate, `Idempotency-Key` + payload hash 409 | **VERIFIED PASS** | `PostgresTestcontainersIT` (2/2 on PG 16), `TomatoLiveIntegrationTest` |
| **M3** | Rider location ingestion (Redis GEO, 5s pings, atomic Lua out-of-order protection, 60s offline eviction) | **VERIFIED PASS** | `RealStackTestcontainersIT` (Redis 7 Lua), `RiderLocationOptimizationTest` (2/2) |
| **M4** | Async dispatch worker (Redis Streams, 30s offers, cooldown retry, independent expiry TX, no double assignment, capacity safe) | **VERIFIED PASS** | `RealStackTestcontainersIT` (PG 16 + Redis 7), `OfferExpiryLockOrderTest` (2/2), `DispatchRetryCooldownTest` (3/3), `DispatchConcurrencyTest` (4/4) |
| **M5** | Live tracking (SSE, `id:`, `Last-Event-ID` replay, TTL cleanup, 15s heartbeats, multi-order ETA) | **VERIFIED PASS** | `TrackingSseCleanupTest` (2/2), `MultiOrderEtaTest` (2/2), `ReliabilityFeaturesTest` (2/2), live Docker SSE probe |
| **M6** | Signed payment webhook (raw-body HMAC-SHA256, constant-time compare, timestamp window, replay protection, concurrent safe) | **VERIFIED PASS** | `RealStackTestcontainersIT` (parallel 200/409 on PG 16), `TomatoLiveIntegrationTest` |
| **M7** | AI support (OpenAI tool calling + greeting routing + fact validation + deterministic DB fallback + `GET /api/ops/delays/summary`) | **VERIFIED PASS** | `AiGroundingAndGreetingTest` (4/4), `TomatoLiveIntegrationTest` |
| **G1** | Integration tests for dispatch races | **VERIFIED PASS** | `DispatchConcurrencyTest` + `RealStackTestcontainersIT` (real PG 16 + Redis 7) |
| **G2** | Load simulator (100 moving riders, 300 orders, 5s pings, delivery progression) | **VERIFIED PASS (local)** | 300/300 created, 0× 429, 0× 500, 0 dupes, 0 cap violations, 137.5 req/s |
| **Bonus** | Real 2-order batching, real surge-aware dispatch, distributed per-user rate limiting | **VERIFIED PASS** | `BatchingAndSurgeDispatchTest` (4/4), `RateLimitFilterTest` (4/4) |

---

## Core API Endpoints

| Method | Path | Auth | Notes |
|---|---|---|---|
| `POST` | `/api/auth/register` | Public | `CUSTOMER`, `RESTAURANT`, `RIDER` only (`ADMIN` -> `403`) |
| `POST` | `/api/auth/login` | Public | Returns JWT access token |
| `GET` | `/api/auth/me` | JWT | Authenticated profile |
| `POST` | `/api/orders` | `CUSTOMER` | Requires `Idempotency-Key`; server computes total; returns `id`, `status`, `total` |
| `POST` | `/api/orders/{id}/status` | Role-scoped | Strict state machine + payment gate |
| `GET` | `/api/orders/{id}` | Authorized | Order details (`id`, `status`, `total`) |
| `GET` | `/api/orders` | JWT | Scoped order listing |
| `POST` | `/api/riders/{id}/location` | `RIDER`/`ADMIN` | Atomic Redis Lua GEO update + SSE push |
| `GET` | `/api/riders/{id}/offers` | `RIDER`/`ADMIN` | Exact `{ "offers": [{ "offer_id", "order_id" }] }` |
| `POST` | `/api/riders/{id}/offers/{offerId}/accept` | `RIDER` | Atomic accept + capacity reservation + multi-order ETA refresh |
| `GET` | `/api/orders/{id}/track` | Owner/`ADMIN` | SSE (`?token=` supported for `EventSource`, `Last-Event-ID` replay) |
| `POST` | `/api/payments/webhook` | `X-Signature` | Exact raw-body `HMAC-SHA256(secret, "<t>.<raw body>")` |
| `POST` | `/api/support/ask` | Owner/`ADMIN` | Greeting routing + OpenAI tools + fact-validated DB fallback |
| `POST` | `/api/eval/actors` | `EVAL_MODE=true` | Exact evaluator actor provisioning contract |
| `GET` | `/api/ops/dashboard` | `ADMIN` | KPIs, surge multiplier, `surgeActive`, `effectiveSearchRadiusKm` |
| `GET` | `/api/ops/delays/summary` | `ADMIN` | Active delay reason breakdown & delayed restaurants |
| `GET` | `/api/ops/system-health` | `ADMIN` | PostgreSQL, Redis, Streams, DLQ, worker, SSE health |
| `POST` | `/api/ops/assistant` | `ADMIN` | Natural greetings + fleet-wide grounded ops Q&A |
| `GET` | `/actuator/prometheus` | JWT | Custom dispatch/SSE/webhook + Hikari/JVM metrics |
| `GET` | `/api/health` | Public | Lightweight JSON health check |
| `GET` | `/docs` | Public | Swagger UI |

---

## Automated Evaluation Hooks

Enabled **only** when `EVAL_MODE=true` (`render.eval.yaml` for evaluation deployments; `render.yaml` keeps `EVAL_MODE=false` for normal production).

- `POST /api/eval/actors` — accepts `{ riders, restaurants, customers, near: { lat, lng }, rider_capacity }` and returns `{ riders: [{ id, token, capacity }], restaurants: [{ id, token }], customers: [{ id, token }] }`.
- `GET /api/riders/{id}/offers` — returns `{ "offers": [{ "offer_id": "...", "order_id": "..." }] }`.
- `POST /api/payments/webhook` — verified with `PAYMENT_WEBHOOK_SECRET` (set in Render Dashboard, never committed).

---

## Local Setup (Docker Compose)

### Prerequisites
- Docker Desktop (with Compose v2)
- Optional (for running Maven locally): Java 25 JDK, Maven 3.9+, Node.js 22+

```bash
cp .env.example .env
docker compose up -d --build
```

- **Web Console & Live Map (Leaflet + OpenStreetMap):** `http://localhost:8080`
- **Swagger UI:** `http://localhost:8080/docs`
- **Health:** `http://localhost:8080/api/health`

### Development-Only Seed Accounts (`dev` profile only)
Password for all local demo accounts: `DemoPass!123` (never use in production):
- `admin@tomato.live` (`ADMIN`)
- `customer@tomato.live` (`CUSTOMER`)
- `kitchen@tomato.live` (`RESTAURANT`)
- `rider@tomato.live` (`RIDER`)

---

## Environment Variables

Configure via `.env` (local) or Render Dashboard (never commit real secrets).

| Variable | Description |
|---|---|
| `SPRING_PROFILES_ACTIVE` | `dev` or `prod` |
| `PORT` / `SERVER_PORT` | HTTP port (default `8080`) |
| `DATABASE_URL` | PostgreSQL JDBC URL (Render `postgres://`/`postgresql://` auto-normalized) |
| `DATABASE_USERNAME` / `DATABASE_PASSWORD` | PostgreSQL credentials |
| `REDIS_URL` | Optional full `redis://`/`rediss://` URL (auto-normalized) |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | Individual Redis connection settings |
| `JWT_SECRET` | Random 32+ char HMAC signing secret |
| `PAYMENT_WEBHOOK_SECRET` | HMAC-SHA256 webhook verification secret |
| `EVAL_MODE` | `true` for assignment evaluation only, `false` in normal prod |
| `FRONTEND_ORIGIN` | Allowed CORS origin(s), comma-separated |
| `TRUSTED_PROXIES` | Optional comma-separated proxy IPs/CIDRs trusted for `X-Forwarded-For` |
| `OPENAI_API_KEY` / `OPENAI_MODEL` | Optional OpenAI API settings (default `gpt-4o-mini`; deterministic fallback if unset) |

---

## Repository Structure

```text
src/main/java/com/tomato/live/
├── auth, customer, restaurant, rider, order, payment
├── location, dispatch, tracking, support, notification
├── evaluation, worker, security, config, common
src/main/resources/
├── application.yml, application-dev.yml, application-prod.yml
├── db/migration/ (V1__init_schema.sql, V2__idempotency_request_hash.sql)
└── static/ (index.html, css/app.css, js/{api,views,app}.js)
monitoring/ (prometheus.yml, grafana-dashboard.json)
scripts/simulate-dispatch.js
render.yaml (normal prod) & render.eval.yaml (evaluation deployment)
.github/workflows/ci.yml
```

---

## Testing & Verification Log (Real Output)

Environment: **Java 25.0.2**, **Maven 3.9.6**, **Docker Desktop**, **Node.js 24.21.0**.

```bash
# 1. Full unit, security, integration & concurrency suite (H2 PG-mode + TestRedisAdapters)
mvn -B clean test
# -> BUILD SUCCESS | Tests run: 39, Failures: 0, Errors: 0, Skipped: 0 (29.093 s)

# 2. Real PostgreSQL 16 Testcontainers (Flyway V1 + V2, concurrent Idempotency-Key + 409 mismatch)
mvn -B test -Dtest=PostgresTestcontainersIT
# -> BUILD SUCCESS | Tests run: 2, Failures: 0, Errors: 0, Skipped: 0 (44.368 s)

# 3. Real PostgreSQL 16 + Redis 7 Testcontainers (Lua GEO, concurrent webhooks, 100x accept, 50x worker, cap 1/2)
mvn -B test -Dtest=RealStackTestcontainersIT
# -> BUILD SUCCESS | Tests run: 4, Failures: 0, Errors: 0, Skipped: 0 (13.26 s)

# 4. Plain JS syntax check
node --check src/main/resources/static/js/views.js  # -> VIEWS_JS_OK
```

---

## Load Simulator (Local / Staging ONLY)

Safety guard refuses non-local URLs unless `ALLOW_NON_LOCAL=true`. Never run against production.

```bash
BASE_URL=http://localhost:8080 WEBHOOK_SECRET=whsec_aiopen_r2_test RIDERS=100 ORDERS=300 WINDOW_SEC=120 node scripts/simulate-dispatch.js
```

### Measured Local Docker Benchmark (Phase 2 Run — `100 riders x 300 orders`, cap 2, 120s window)

| Metric | Measured Value |
|---|---:|
| Duration | **35.9 s** *(finished 84s early)* |
| Total HTTP Requests / Throughput | **4,935 (137.5 req/s)** |
| Orders Created / `READY` | **300 / 300** |
| Orders Assigned / Picked Up / Delivered | **437 / 334 / 315** *(includes 137 leftover `READY` orders drained from earlier local runs)* |
| Pending / Stuck `READY` Orders | **0** |
| Duplicate Assignment Violations | **0** |
| Rider Capacity Violations | **0** |
| HTTP 429 (Total / Orders) | **0 / 0** |
| HTTP 500 (Total / Orders) | **0 / 0** |
| Latency `p50 / p95 / p99` (ms) | **52.4 / 121.3 / 181.5** |
| Avg Dispatch-to-Accept Time (s) | **11.74** |
| Rider Utilization | **100 / 100 (100.0%)** |
| Redis `XLEN` / `DLQ` / `XPENDING` | **763 / 0 / 0** |

---

## Render Deployment

1. **Normal production:** deploy with [`render.yaml`](render.yaml) (`EVAL_MODE=false`).
2. **Assignment evaluation:** deploy with [`render.eval.yaml`](render.eval.yaml) (`EVAL_MODE=true`) and set `PAYMENT_WEBHOOK_SECRET` in Render Dashboard.
3. Add `DATABASE_URL`, `DATABASE_USERNAME`, `DATABASE_PASSWORD`, `REDIS_URL`, `JWT_SECRET`, `PAYMENT_WEBHOOK_SECRET`, `FRONTEND_ORIGIN` (`TRUSTED_PROXIES` and `OPENAI_API_KEY` optional).
4. Verify `GET /api/health` and `GET /docs` over HTTPS.

---

## AI Usage Log

- **Tools used:** AI engineering assistance helped scaffold boilerplate, Flyway DDL, Mermaid diagrams, and the initial CSS/JS layout, and assisted with audit reviews, test authoring, and documentation.
- **Configured runtime AI provider:** OpenAI Chat Completions (`OPENAI_MODEL`, default `gpt-4o-mini`) via `AiSupportService` calling 4 verified backend tools (`getOrderDetails`, `getRiderLocation`, `calculateOrderETA`, `classifyDelayReason`).
- **Hallucination protection:** Greetings bypass DB snapshots; generated LLM replies are validated against verified DB `OrderStatus` and replaced by a clearly labeled `deterministic-db-fallback` if contradicting or unavailable.

---

## Security Considerations

- Rotate `JWT_SECRET` to invalidate all active stateless JWTs immediately if a compromise is suspected.
- Public `ADMIN` registration is disabled (`403 PRIVILEGED_ROLE_FORBIDDEN`). Audit existing prod admins with read-only SQL before demoting/disabling any suspicious accounts.
- Never commit `.env`, DB passwords, `JWT_SECRET`, or API keys.

## Known Limitations & Future Improvements

- ETA uses Haversine distance (`24 km/h` average city speed) rather than a live road-traffic routing API (OSRM / Google Routes).
- SSE replay ring buffer is in-memory per JVM; cross-instance replay can be backed by Redis Streams in future horizontal scaling.
- Stateless JWTs have no refresh-token rotation endpoint yet.
- Safety-net recovery uses `DispatchMaintenanceScheduler.retryUnassignedReadyOrders` rather than a dedicated transactional outbox DB table.
- Production smoke test against `https://tomato-live-4.onrender.com/` requires explicit manual approval and valid Render environment configuration.

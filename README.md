# Tomato Live

A production-style **food delivery order dispatch and live-tracking backend** built with **Java 25, Spring Boot 3.5, PostgreSQL 16, Flyway, and Redis 7**.

Designed to handle ~50,000 orders/day in a single city with strict concurrency correctness, HMAC-SHA256 raw-body payment webhooks, Redis GEO rider discovery, asynchronous Redis Streams dispatch, SSE live tracking with ETA updates, database-grounded AI support, exact automated evaluation hooks, and a smooth-scroll 3D editorial operations landing page & live console.

---

## Feature Status Table

| Module | Requirement | Status | Key Endpoints / Components |
|---|---|---|---|
| **M1** | JWT Auth & RBAC (4 roles, BCrypt, uniform errors) | Implemented | `POST /api/auth/register`, `POST /api/auth/login`, `GET /api/auth/me` |
| **M2** | Orders, Idempotency-Key, server total, state machine | Implemented | `POST /api/orders`, `POST /api/orders/{id}/status`, `GET /api/orders/{id}` |
| **M3** | Rider location in Redis GEO, 60s offline cutoff | Implemented | `POST /api/riders/{id}/location`, `RedisRiderLocationStore` |
| **M4** | Async Redis Streams dispatch, 30s offers, concurrency safety | Implemented | `DispatchService`, `DispatchStreamWorker`, `DispatchMaintenanceScheduler` |
| **Offers** | Rider offers list & atomic acceptance | Implemented | `GET /api/riders/{id}/offers`, `POST /api/riders/{id}/offers/{offerId}/accept` |
| **M5** | SSE live tracking & ETA updates | Implemented | `GET /api/orders/{id}/track`, `RedisTrackingEventBus`, `EtaService` |
| **M6** | Raw-body HMAC-SHA256 payment webhook & replay defense | Implemented | `POST /api/payments/webhook` |
| **M7** | AI support with OpenAI tool calling + DB fallback | Implemented | `POST /api/support/ask`, `SupportToolsService`, `AiSupportService` |
| **Eval** | Automated evaluation hooks (`EVAL_MODE=true` only) | Implemented | `POST /api/eval/actors` |
| **Bonus** | 2-order batching awareness, surge scoring, rate limiting, ops dashboard | Implemented | `RateLimitFilter`, `GET /api/ops/dashboard`, `GET /api/ops/metrics` |
| **UI** | Apple-font delivery operations console (zero emojis) & live API playground | Implemented | `/` (`index.html`), Swagger UI at `/docs` |
| **Observability** | Prometheus metrics, Grafana dashboard, Redis DLQ & worker telemetry | Implemented | `/actuator/prometheus`, `/api/ops/system-health`, `monitoring/` |

---

## Technology Stack

- **Backend:** Java 25, Spring Boot 3.5.16, Maven, Spring Web, Spring Security, Spring Data JPA, Hibernate, Bean Validation, SSE
- **Database:** PostgreSQL 16, Flyway (`V1__init_schema.sql`)
- **Cache / Geo / Queue / PubSub:** Redis 7 (`GEOADD`/`GEOSEARCH`, `ZSET`, Redis Streams, Redis Pub/Sub)
- **Auth:** JJWT 0.12.6 (HMAC JWT), BCrypt
- **Docs:** Springdoc OpenAPI 2.8.17 (Swagger UI at `/docs`)
- **AI:** OpenAI Chat Completions tool/function calling (with deterministic database fallback when unconfigured)
- **Testing:** JUnit 5, Spring Boot Test, MockMvc, H2 (PostgreSQL mode), Testcontainers (PostgreSQL 16)
- **Deployment:** Docker (multi-stage non-root build), Docker Compose, Render (`render.yaml`)

---

## Quick Start (Docker Compose)

```bash
cp .env.example .env
docker compose up --build
```

Services started:
- **API & 3D Web Console:** `http://localhost:8080`
- **Swagger UI:** `http://localhost:8080/docs`
- **Health Check:** `http://localhost:8080/actuator/health` and `http://localhost:8080/api/health`
- **PostgreSQL 16:** `localhost:5432`
- **Redis 7:** `localhost:6379`

---

## Local Development (Without Docker for App)

### Prerequisites
- Java 25 (JDK)
- Maven 3.9+
- PostgreSQL 16 running on `localhost:5432` with database `tomato_live`
- Redis 7 running on `localhost:6379`

### Run
```bash
cp .env.example .env
mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

---

## Environment Variables

See [`.env.example`](.env.example). Never commit real secrets.

| Variable | Description | Default (`dev`) |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | Active profile (`dev` / `prod`) | `dev` |
| `SERVER_PORT` | HTTP port (`PORT` takes precedence on Render) | `8080` |
| `DATABASE_URL` | PostgreSQL JDBC URL | `jdbc:postgresql://localhost:5432/tomato_live` |
| `DATABASE_USERNAME` | PostgreSQL username | `postgres` |
| `DATABASE_PASSWORD` | PostgreSQL password | `change_me` |
| `REDIS_HOST` | Redis hostname (or pass Render `REDIS_URL`) | `localhost` |
| `REDIS_PORT` | Redis port | `6379` |
| `REDIS_PASSWORD` | Redis password (optional) | *(empty)* |
| `REDIS_URL` | Optional full `redis://` / `rediss://` URL (auto-normalized by `RenderEnvNormalizer`) | *(empty)* |
| `JWT_SECRET` | Minimum 32-char HMAC secret for JWT signing | dev placeholder |
| `PAYMENT_WEBHOOK_SECRET` | HMAC-SHA256 webhook secret | `whsec_aiopen_r2_test` |
| `EVAL_MODE` | Enables `POST /api/eval/actors` | `true` (set `false` in prod!) |
| `OPENAI_API_KEY` | Optional OpenAI API key for tool calling | *(empty -> DB fallback)* |
| `OPENAI_MODEL` | OpenAI model name | `gpt-4o-mini` |
| `FRONTEND_ORIGIN` | Allowed CORS origin(s), comma-separated | `http://localhost:3000` |

---

## Demo Logins (`dev` profile only)

Seeded automatically by `DevDataSeeder` when running with `SPRING_PROFILES_ACTIVE=dev`. Password for all demo accounts: `DemoPass!123`.

| Role | Email |
|---|---|
| `ADMIN` | `admin@tomato.live` |
| `CUSTOMER` | `customer@tomato.live` |
| `RESTAURANT` | `kitchen@tomato.live` |
| `RIDER` | `rider@tomato.live` |

---

## Core API Endpoints

| Method | Path | Auth | Notes |
|---|---|---|---|
| `POST` | `/api/auth/register` | Public | Create account with role |
| `POST` | `/api/auth/login` | Public | Returns JWT token |
| `GET` | `/api/auth/me` | JWT | Current user profile |
| `GET` | `/api/restaurants` | Public | List restaurants |
| `GET` | `/api/restaurants/{id}/menu` | Public | List menu items |
| `POST` | `/api/restaurants/{id}/menu` | `RESTAURANT`/`ADMIN` | Add menu item |
| `POST` | `/api/orders` | `CUSTOMER` | Requires `Idempotency-Key`; server computes total |
| `POST` | `/api/orders/{id}/status` | Role-scoped | Enforces transitions + payment gate |
| `GET` | `/api/orders/{id}` | Authorized actor | Fetch single order |
| `GET` | `/api/orders` | JWT | List actor's own orders |
| `POST` | `/api/riders/{id}/location` | `RIDER`/`ADMIN` | Writes Redis GEO + last-seen; notifies SSE |
| `GET` | `/api/riders/{id}/offers` | `RIDER`/`ADMIN` | Exact `{ "offers": [{ "offer_id", "order_id" }] }` |
| `POST` | `/api/riders/{id}/offers/{offerId}/accept` | `RIDER` | Atomic accept + capacity reservation |
| `GET` | `/api/orders/{id}/track` | `CUSTOMER` owner / `ADMIN` | SSE live stream (`?token=` supported for `EventSource`) |
| `POST` | `/api/payments/webhook` | `X-Signature` | Exact raw-body HMAC-SHA256 verification |
| `POST` | `/api/support/ask` | `CUSTOMER` owner / `ADMIN` | OpenAI tools + deterministic DB fallback |
| `POST` | `/api/eval/actors` | `EVAL_MODE=true` only | Exact evaluator actor provisioning contract |
| `GET` | `/api/ops/dashboard` | `ADMIN` | Order, rider, offer, surge, SSE metrics |
| `GET` | `/api/health` | Public | Simple JSON health check |
| `GET` | `/docs` | Public | Swagger UI |

---

## Automated Evaluation Mode

Set `EVAL_MODE=true` and `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test`.

- `POST /api/eval/actors` is conditionally registered (`@ConditionalOnProperty(name = "app.eval.mode", havingValue = "true")`), so in production with `EVAL_MODE=false` it does not exist.
- `GET /api/riders/{id}/offers` returns `{ "offers": [ { "offer_id": "...", "order_id": "..." } ] }`.
- `POST /api/payments/webhook` verifies `HMAC-SHA256(secret, "<t>.<raw body>")` using constant-time comparison.

---

## Testing

```bash
# Run full unit, integration, and concurrency test suite
mvn -B test
```

### Verified Test Results (Local Run)

`mvn -B test` -> **`BUILD SUCCESS`** (`Tests run: 12, Failures: 0, Errors: 0, Skipped: 0`, Java 25.0.2, Spring Boot 3.5.16):
- `TomatoLiveIntegrationTest` (**3/3 passed**):
  - `authAndRbacFlow`: register, valid login, invalid login (`401 INVALID_CREDENTIALS`), unauthorized access (`401`), customer blocked from admin ops (`403`).
  - `orderIdempotencyPaymentWebhookAndStateMachine`: exact `POST /api/eval/actors` contract, server-calculated total overriding spoofed `1.00 -> 250.00`, duplicate `Idempotency-Key` replay returning original order, cross-customer `403`, payment gate blocking `ACCEPTED`, invalid HMAC (`401`), stale timestamp (`401`), amount mismatch (`400`), valid webhook (`200`), replay rejection (`409`), illegal `PLACED -> READY` transition (`409`), `PLACED -> ACCEPTED -> READY` publishing dispatch event.
  - `dispatchTrackingAndSupportFlow`: nearest online rider selected while stale (>60s) rider excluded, exact `GET /api/riders/{id}/offers` contract (`offer_id`, `order_id`), expired offer late accept rejected (`410 GONE`) and rotated to next rider, duplicate accept rejected (`409`), rider location update ownership check (`403`), SSE auth blocking non-owner (`403`), AI support returning real DB/Redis facts via deterministic fallback, unauthorized customer (`403`), unknown order (`404`).
- `DispatchConcurrencyTest` (**4/4 passed**):
  - `hundredConcurrentAcceptsYieldSingleAssignment`: 100 simultaneous accepts on the same order -> **1 assigned, 99 rejected**.
  - `parallelWorkersCreateSinglePendingOffer`: 50 simultaneous workers dispatching the same order -> **1 pending offer**.
  - `riderCapacityNeverExceeded`: 20 simultaneous offers on capacity-2 rider -> **2 assigned, active_orders == 2**.
  - `stressHundredRidersThreeHundredOrders`: 100 riders x 300 orders -> **0 duplicate assignments, 0 capacity violations**.
- `OpsPlatformApiTest` (**1/1 passed**): ops dashboard, map, riders, dispatch, order timeline, system health, and assistant endpoints.
- `ReliabilityFeaturesTest` (**2/2 passed**): out-of-order GPS ping drop in `RedisRiderLocationStore` and SSE active subscriber gauge + `Last-Event-ID` replay in `TrackingSseService`.
- `RenderEnvNormalizerTest` (**2/2 passed**): auto-normalization of Render `postgres://`/`postgresql://` and `redis://`/`rediss://` URLs.

> **Note:** `mvn -B test` runs the H2 PostgreSQL-mode test profile with `src/test/java/com/tomato/live/TestRedisAdapters.java` so every SQL lock, atomic conditional UPDATE, CHECK constraint, and UNIQUE constraint executes locally without requiring Docker. Production code keeps pure PostgreSQL + Flyway + Redis implementations with zero test leakage.

### Real PostgreSQL Testcontainers Test
`PostgresTestcontainersIT` is annotated with `@Testcontainers(disabledWithoutDocker = true)` and verifies Flyway `V1__init_schema.sql` against a real `postgres:16-alpine` container (run via Maven when Docker is available: `mvn -B test -Dtest=PostgresTestcontainersIT`).

---

## Load Simulator

Drive real HTTP APIs (100 moving riders, 300 orders, 5s GPS pings, signed webhooks, offer timeouts & acceptances):

```bash
BASE_URL=http://localhost:8080 WEBHOOK_SECRET=whsec_aiopen_r2_test RIDERS=100 ORDERS=300 node scripts/simulate-dispatch.js
```

### Measured Local Docker Results (`100 riders x 300 orders`, capacity 2, 30s offer window)

| Metric | Before Pending-Offer Spread Fix | After Pending-Offer Spread Fix |
|---|---|---|
| Orders Created / Marked `READY` | 159 / 159 *(single-IP 429 rate limit hit)* | **300 / 300** *(0 rate-limited, 0 failed)* |
| Total HTTP Requests / Throughput | — | **3,804 (97.8 req/s)** in 38.9 s |
| Successful Assignments | 15 | **97** |
| Rejected / Contended Accepts | 125 | **0** |
| Offers Left to Timeout (~10% sim) | 15 | 8 |
| Duplicate Assignment Violations | **0** | **0** |
| Rider Capacity Violations | **0** | **0** |
| Latency `p50 / p95 / p99` (ms) | 95.4 / 195.0 / 246.2 | 110.8 / 436.7 / 718.6 |
| Redis Stream Pending (`XPENDING`) / DLQ | 0 / 0 | **0 / 0** |

*Note:* The 30-second simulator window naturally leaves orders queued when total rider capacity + active pending offers are saturated; the safety-net scheduler (`DispatchMaintenanceScheduler.retryUnassignedReadyOrders`) retries unassigned `READY` orders every 10 seconds.

---

## Observability & Monitoring

- **Prometheus scrape endpoint:** `GET /actuator/prometheus` (JWT-authenticated; exposes `tomato_dispatch_worker_processed_total`, `tomato_dispatch_worker_errors_total`, `tomato_dispatch_worker_dlq_total`, `tomato_dispatch_worker_recovered_total`, `tomato_sse_active_subscribers`, `tomato_payment_webhook_success_total`, `tomato_payment_webhook_failures_total`, plus JVM/HTTP/HikariCP metrics).
- **Config files:** [`monitoring/prometheus.yml`](monitoring/prometheus.yml) and [`monitoring/grafana-dashboard.json`](monitoring/grafana-dashboard.json).
- **Ops Health:** `GET /api/ops/system-health` includes PostgreSQL latency, Redis latency, dispatch stream length, DLQ status (`tomato:dispatch:dlq`), and worker telemetry (`running`, `groupReady`, `processedCount`, `recoveredCount`, `dlqCount`, `errorCount`).

---

## Reliability Highlights

- **Redis Streams dispatch worker:** consumer groups (`dispatch-workers`), `XPENDING`/`XCLAIM` stale message recovery, exponential backoff retries (up to 60s), Dead-Letter Queue (`tomato:dispatch:dlq`), graceful `@PreDestroy` shutdown, and orphan `READY` order safety-net re-dispatch.
- **Pending-offer saturation control:** `DispatchService` counts unexpired `PENDING` offers per rider (`max-candidates: 100`) so bursts spread across nearby available riders instead of dogpiling the closest few.
- **GPS ordering safety:** `RedisRiderLocationStore` drops out-of-order pings older than the last stored `ts`.
- **Resilient SSE:** monotonic event IDs (`id:`), bounded per-order replay buffer supporting `Last-Event-ID`, 15s `heartbeat` events, `Cache-Control: no-cache`, and `X-Accel-Buffering: no` proxy headers.
- **Distributed rate limiting:** `RateLimitFilter` uses atomic Redis `INCR` + `EXPIRE` under `tomato:ratelimit:*` with automatic local fallback when Redis is unavailable.

---

## Deployment (Render)

1. Push the repository to a **public GitHub repo** (verify no secrets in git history).
2. Provision managed PostgreSQL 16 and Redis 7 instances.
3. Connect the repo on Render using [`render.yaml`](render.yaml).
4. Configure required env vars (`DATABASE_URL`, `DATABASE_USERNAME`, `DATABASE_PASSWORD`, `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD`, `PAYMENT_WEBHOOK_SECRET`, `FRONTEND_ORIGIN`).
5. Keep `EVAL_MODE=false` in production unless explicitly required by the evaluator.
6. Verify `/actuator/health`, `/api/health`, and `/docs` over HTTPS in an incognito window.

---

## AI Usage Log

- AI assistance was used to scaffold Spring Boot boilerplate, Flyway SQL migration DDL, Javadoc/documentation, Mermaid diagrams, and the initial CSS/JS layout for the 3D editorial console.
- All security-critical paths (raw-body HMAC verification, constant-time signature comparison, JWT RBAC ownership checks, order state machine payment gating, atomic conditional SQL updates, pessimistic row locks, unique constraints, and `EVAL_MODE` conditional registration) were reviewed and verified with automated integration and concurrency tests.

---

## Known Limitations

- ETA calculations use Haversine distance with a configurable average city speed (`24 km/h`) rather than live turn-by-turn traffic routing.
- Refresh token rotation is not yet implemented; JWT access tokens use configurable expiration (`JWT_EXPIRATION_MS`, default 24h).
- `PostgresTestcontainersIT` is named `*IT.java` so it is not executed by default `mvn -B test`; run explicitly with `mvn -B test -Dtest=PostgresTestcontainersIT` when Docker is available.
- Live AI tool calling uses OpenAI when `OPENAI_API_KEY` is configured and otherwise returns deterministic facts directly from PostgreSQL and Redis.
- Render deployment requires valid environment variables (`DATABASE_URL`, `DATABASE_USERNAME`, `DATABASE_PASSWORD`, `REDIS_URL` or `REDIS_HOST`/`REDIS_PORT`/`REDIS_PASSWORD`, `JWT_SECRET`, `PAYMENT_WEBHOOK_SECRET`, `FRONTEND_ORIGIN`) and pushing the latest commit to `main`.

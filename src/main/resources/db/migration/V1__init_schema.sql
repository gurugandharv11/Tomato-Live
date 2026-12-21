-- Tomato Live Core Schema (PostgreSQL 16+)
-- Uses UUID primary keys, strict foreign keys, monetary NUMERIC(12,2), and uniqueness guarantees
-- for order idempotency, payment webhook replay defense, and single-active-assignment dispatch.

CREATE TABLE users (
    id              UUID PRIMARY KEY,
    email           VARCHAR(255) NOT NULL UNIQUE,
    password_hash   VARCHAR(255) NOT NULL,
    full_name       VARCHAR(160) NOT NULL,
    role            VARCHAR(32)  NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_users_role CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN'))
);

CREATE TABLE customers (
    id              UUID PRIMARY KEY,
    user_id         UUID         NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    phone           VARCHAR(32),
    default_address VARCHAR(500),
    lat             DOUBLE PRECISION,
    lng             DOUBLE PRECISION,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE restaurants (
    id              UUID PRIMARY KEY,
    user_id         UUID         NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    name            VARCHAR(200) NOT NULL,
    address         VARCHAR(500) NOT NULL,
    lat             DOUBLE PRECISION NOT NULL,
    lng             DOUBLE PRECISION NOT NULL,
    cuisine_type    VARCHAR(100),
    is_open         BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE menu_items (
    id              UUID PRIMARY KEY,
    restaurant_id   UUID         NOT NULL REFERENCES restaurants(id) ON DELETE CASCADE,
    name            VARCHAR(200) NOT NULL,
    description     VARCHAR(500),
    price           NUMERIC(12, 2) NOT NULL,
    available       BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_menu_items_price CHECK (price > 0)
);

CREATE INDEX idx_menu_items_restaurant ON menu_items(restaurant_id);

CREATE TABLE riders (
    id              UUID PRIMARY KEY,
    user_id         UUID         NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    vehicle_type    VARCHAR(40)  NOT NULL DEFAULT 'BIKE',
    capacity        INTEGER      NOT NULL DEFAULT 2,
    active_orders   INTEGER      NOT NULL DEFAULT 0,
    status          VARCHAR(24)  NOT NULL DEFAULT 'OFFLINE',
    last_lat        DOUBLE PRECISION,
    last_lng        DOUBLE PRECISION,
    last_seen_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_riders_capacity CHECK (capacity > 0),
    CONSTRAINT chk_riders_active_orders CHECK (active_orders >= 0 AND active_orders <= capacity),
    CONSTRAINT chk_riders_status CHECK (status IN ('ONLINE', 'OFFLINE', 'BUSY'))
);

CREATE INDEX idx_riders_status_seen ON riders(status, last_seen_at);

CREATE TABLE orders (
    id                  UUID PRIMARY KEY,
    customer_id         UUID         NOT NULL REFERENCES customers(id),
    restaurant_id       UUID         NOT NULL REFERENCES restaurants(id),
    assigned_rider_id   UUID         REFERENCES riders(id),
    status              VARCHAR(32)  NOT NULL,
    payment_status      VARCHAR(32)  NOT NULL DEFAULT 'PENDING',
    total               NUMERIC(12, 2) NOT NULL,
    delivery_address    VARCHAR(500),
    delivery_lat        DOUBLE PRECISION,
    delivery_lng        DOUBLE PRECISION,
    idempotency_key     VARCHAR(160) NOT NULL,
    notes               VARCHAR(500),
    placed_at           TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    accepted_at         TIMESTAMPTZ,
    ready_at            TIMESTAMPTZ,
    picked_up_at        TIMESTAMPTZ,
    delivered_at        TIMESTAMPTZ,
    cancelled_at        TIMESTAMPTZ,
    version             BIGINT       NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_orders_status CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    CONSTRAINT chk_orders_payment_status CHECK (payment_status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'REFUNDED')),
    CONSTRAINT chk_orders_total CHECK (total >= 0),
    CONSTRAINT uq_orders_customer_idempotency UNIQUE (customer_id, idempotency_key)
);

CREATE INDEX idx_orders_customer ON orders(customer_id);
CREATE INDEX idx_orders_restaurant ON orders(restaurant_id);
CREATE INDEX idx_orders_rider ON orders(assigned_rider_id);
CREATE INDEX idx_orders_status ON orders(status);
CREATE INDEX idx_orders_created_at ON orders(created_at DESC);

CREATE TABLE order_items (
    id              UUID PRIMARY KEY,
    order_id        UUID         NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    menu_item_id    UUID         REFERENCES menu_items(id),
    item_name       VARCHAR(200) NOT NULL,
    unit_price      NUMERIC(12, 2) NOT NULL,
    quantity        INTEGER      NOT NULL,
    line_total      NUMERIC(12, 2) NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_order_items_qty CHECK (quantity > 0),
    CONSTRAINT chk_order_items_price CHECK (unit_price >= 0)
);

CREATE INDEX idx_order_items_order ON order_items(order_id);

CREATE TABLE idempotency_records (
    id              UUID PRIMARY KEY,
    customer_id     UUID         NOT NULL REFERENCES customers(id) ON DELETE CASCADE,
    idempotency_key VARCHAR(160) NOT NULL,
    order_id        UUID         NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    response_body   TEXT         NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_idempotency_customer_key UNIQUE (customer_id, idempotency_key)
);

CREATE TABLE payments (
    id                  UUID PRIMARY KEY,
    order_id            UUID         NOT NULL UNIQUE REFERENCES orders(id) ON DELETE CASCADE,
    amount              NUMERIC(12, 2) NOT NULL,
    currency            VARCHAR(10)  NOT NULL DEFAULT 'INR',
    status              VARCHAR(32)  NOT NULL,
    provider_event_id   VARCHAR(160),
    verified_at         TIMESTAMPTZ,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_payments_status CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'REFUNDED'))
);

CREATE TABLE payment_webhook_events (
    id              UUID PRIMARY KEY,
    event_id        VARCHAR(160) NOT NULL UNIQUE,
    event_type      VARCHAR(100) NOT NULL,
    order_id        UUID         REFERENCES orders(id),
    payload_hash    VARCHAR(128) NOT NULL,
    signature_ts    BIGINT       NOT NULL,
    processed_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    status          VARCHAR(32)  NOT NULL DEFAULT 'PROCESSED'
);

CREATE INDEX idx_webhook_events_order ON payment_webhook_events(order_id);

CREATE TABLE delivery_offers (
    id              UUID PRIMARY KEY,
    order_id        UUID         NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    rider_id        UUID         NOT NULL REFERENCES riders(id) ON DELETE CASCADE,
    status          VARCHAR(24)  NOT NULL,
    distance_km     DOUBLE PRECISION,
    surge_score     DOUBLE PRECISION,
    offered_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    expires_at      TIMESTAMPTZ  NOT NULL,
    responded_at    TIMESTAMPTZ,
    version         BIGINT       NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_offers_status CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'REJECTED', 'CANCELLED'))
);

CREATE INDEX idx_offers_rider_status ON delivery_offers(rider_id, status);
CREATE INDEX idx_offers_order_status ON delivery_offers(order_id, status);
CREATE INDEX idx_offers_expiry ON delivery_offers(status, expires_at);

-- Guarantee at most ONE pending offer per order at a time in PostgreSQL
CREATE UNIQUE INDEX uq_delivery_offers_one_pending_per_order
    ON delivery_offers(order_id) WHERE status = 'PENDING';

CREATE TABLE delivery_assignments (
    id              UUID PRIMARY KEY,
    order_id        UUID         NOT NULL UNIQUE REFERENCES orders(id) ON DELETE CASCADE,
    rider_id        UUID         NOT NULL REFERENCES riders(id),
    offer_id        UUID         UNIQUE REFERENCES delivery_offers(id),
    status          VARCHAR(24)  NOT NULL,
    assigned_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    completed_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_assignments_status CHECK (status IN ('ACTIVE', 'COMPLETED', 'CANCELLED'))
);

CREATE INDEX idx_assignments_rider_status ON delivery_assignments(rider_id, status);

CREATE TABLE dispatch_events (
    id              UUID PRIMARY KEY,
    order_id        UUID         NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    event_type      VARCHAR(40)  NOT NULL,
    status          VARCHAR(24)  NOT NULL DEFAULT 'PENDING',
    attempt_count   INTEGER      NOT NULL DEFAULT 0,
    last_error      VARCHAR(500),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    processed_at    TIMESTAMPTZ,
    CONSTRAINT chk_dispatch_events_status CHECK (status IN ('PENDING', 'PROCESSING', 'DISPATCHED', 'ASSIGNED', 'EXHAUSTED', 'FAILED'))
);

CREATE INDEX idx_dispatch_events_order ON dispatch_events(order_id);
CREATE INDEX idx_dispatch_events_status ON dispatch_events(status, created_at);

CREATE TABLE order_status_history (
    id              UUID PRIMARY KEY,
    order_id        UUID         NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    from_status     VARCHAR(32),
    to_status       VARCHAR(32)  NOT NULL,
    changed_by      UUID         REFERENCES users(id),
    actor_role      VARCHAR(32),
    reason          VARCHAR(300),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_status_history_order ON order_status_history(order_id, created_at);

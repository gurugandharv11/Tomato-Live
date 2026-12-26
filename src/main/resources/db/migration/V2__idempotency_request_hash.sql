-- V2: Store canonical SHA-256 request payload hash for idempotent order creation
-- Allows returning HTTP 409 when the same Idempotency-Key is reused with a different payload.
ALTER TABLE idempotency_records
    ADD COLUMN IF NOT EXISTS request_hash VARCHAR(64);

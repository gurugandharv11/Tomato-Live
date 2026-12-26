package com.tomato.live.order.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "idempotency_records", uniqueConstraints = {
        @UniqueConstraint(name = "uq_idempotency_customer_key", columnNames = {"customer_id", "idempotency_key"})
})
public class IdempotencyRecord {

    @Id
    private UUID id;

    @Column(name = "customer_id", nullable = false)
    private UUID customerId;

    @Column(name = "idempotency_key", nullable = false, length = 160)
    private String idempotencyKey;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "response_body", nullable = false, columnDefinition = "TEXT")
    private String responseBody;

    @Column(name = "request_hash", length = 64)
    private String requestHash;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected IdempotencyRecord() {}

    public IdempotencyRecord(UUID id, UUID customerId, String idempotencyKey, UUID orderId, String responseBody) {
        this(id, customerId, idempotencyKey, orderId, responseBody, null);
    }

    public IdempotencyRecord(UUID id, UUID customerId, String idempotencyKey, UUID orderId, String responseBody, String requestHash) {
        this.id = id;
        this.customerId = customerId;
        this.idempotencyKey = idempotencyKey;
        this.orderId = orderId;
        this.responseBody = responseBody;
        this.requestHash = requestHash;
        this.createdAt = Instant.now();
    }

    public UUID getId() { return id; }
    public UUID getCustomerId() { return customerId; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public UUID getOrderId() { return orderId; }
    public String getResponseBody() { return responseBody; }
    public String getRequestHash() { return requestHash; }
}

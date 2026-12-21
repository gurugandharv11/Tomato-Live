package com.tomato.live.payment.entity;

import com.tomato.live.order.entity.PaymentStatus;
import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "payments")
public class Payment {

    @Id
    private UUID id;

    @Column(name = "order_id", nullable = false, unique = true)
    private UUID orderId;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false, length = 10)
    private String currency = "INR";

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private PaymentStatus status;

    @Column(name = "provider_event_id", length = 160)
    private String providerEventId;

    @Column(name = "verified_at")
    private Instant verifiedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Payment() {}

    public Payment(UUID id, UUID orderId, BigDecimal amount, PaymentStatus status) {
        this.id = id;
        this.orderId = orderId;
        this.amount = amount;
        this.currency = "INR";
        this.status = status;
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    public void preUpdate() { this.updatedAt = Instant.now(); }

    public UUID getId() { return id; }
    public UUID getOrderId() { return orderId; }
    public BigDecimal getAmount() { return amount; }
    public PaymentStatus getStatus() { return status; }
    public String getProviderEventId() { return providerEventId; }
    public Instant getVerifiedAt() { return verifiedAt; }

    public void markSucceeded(String eventId, Instant verifiedAt) {
        this.status = PaymentStatus.SUCCEEDED;
        this.providerEventId = eventId;
        this.verifiedAt = verifiedAt;
        this.updatedAt = verifiedAt;
    }

    public void markFailed(String eventId, Instant at) {
        this.status = PaymentStatus.FAILED;
        this.providerEventId = eventId;
        this.updatedAt = at;
    }
}

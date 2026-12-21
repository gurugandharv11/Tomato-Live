package com.tomato.live.payment.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "payment_webhook_events")
public class PaymentWebhookEvent {

    @Id
    private UUID id;

    @Column(name = "event_id", nullable = false, unique = true, length = 160)
    private String eventId;

    @Column(name = "event_type", nullable = false, length = 100)
    private String eventType;

    @Column(name = "order_id")
    private UUID orderId;

    @Column(name = "payload_hash", nullable = false, length = 128)
    private String payloadHash;

    @Column(name = "signature_ts", nullable = false)
    private long signatureTs;

    @Column(name = "processed_at", nullable = false)
    private Instant processedAt;

    @Column(nullable = false, length = 32)
    private String status;

    protected PaymentWebhookEvent() {}

    public PaymentWebhookEvent(UUID id, String eventId, String eventType, UUID orderId, String payloadHash, long signatureTs, String status) {
        this.id = id;
        this.eventId = eventId;
        this.eventType = eventType;
        this.orderId = orderId;
        this.payloadHash = payloadHash;
        this.signatureTs = signatureTs;
        this.processedAt = Instant.now();
        this.status = status;
    }

    public UUID getId() { return id; }
    public String getEventId() { return eventId; }
    public String getEventType() { return eventType; }
    public UUID getOrderId() { return orderId; }
    public String getStatus() { return status; }
}

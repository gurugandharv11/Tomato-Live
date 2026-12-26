package com.tomato.live.dispatch.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "dispatch_events")
public class DispatchEvent {

    @Id
    private UUID id;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "event_type", nullable = false, length = 40)
    private String eventType;

    @Column(nullable = false, length = 24)
    private String status;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "processed_at")
    private Instant processedAt;

    protected DispatchEvent() {}

    public DispatchEvent(UUID id, UUID orderId, String eventType) {
        this.id = id;
        this.orderId = orderId;
        this.eventType = eventType;
        this.status = "PENDING";
        this.attemptCount = 0;
        this.createdAt = Instant.now();
    }

    public UUID getId() { return id; }
    public UUID getOrderId() { return orderId; }
    public String getEventType() { return eventType; }
    public String getStatus() { return status; }
    public int getAttemptCount() { return attemptCount; }
    public String getLastError() { return lastError; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getProcessedAt() { return processedAt; }

    public void markAttempt(String status, String error) {
        this.attemptCount++;
        this.status = status;
        this.lastError = error;
        this.processedAt = Instant.now();
    }
}

package com.tomato.live.dispatch.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "delivery_assignments", uniqueConstraints = {
        @UniqueConstraint(name = "uq_assignments_order_id", columnNames = {"order_id"})
})
public class DeliveryAssignment {

    @Id
    private UUID id;

    @Column(name = "order_id", nullable = false, unique = true)
    private UUID orderId;

    @Column(name = "rider_id", nullable = false)
    private UUID riderId;

    @Column(name = "offer_id", unique = true)
    private UUID offerId;

    @Column(nullable = false, length = 24)
    private String status;

    @Column(name = "assigned_at", nullable = false)
    private Instant assignedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected DeliveryAssignment() {}

    public DeliveryAssignment(UUID id, UUID orderId, UUID riderId, UUID offerId, Instant assignedAt) {
        this.id = id;
        this.orderId = orderId;
        this.riderId = riderId;
        this.offerId = offerId;
        this.status = "ACTIVE";
        this.assignedAt = assignedAt;
        this.createdAt = assignedAt;
        this.updatedAt = assignedAt;
    }

    @PreUpdate
    public void preUpdate() { this.updatedAt = Instant.now(); }

    public UUID getId() { return id; }
    public UUID getOrderId() { return orderId; }
    public UUID getRiderId() { return riderId; }
    public UUID getOfferId() { return offerId; }
    public String getStatus() { return status; }
    public Instant getAssignedAt() { return assignedAt; }
    public Instant getCompletedAt() { return completedAt; }

    public void markCompleted(String newStatus, Instant at) {
        this.status = newStatus;
        this.completedAt = at;
        this.updatedAt = at;
    }
}

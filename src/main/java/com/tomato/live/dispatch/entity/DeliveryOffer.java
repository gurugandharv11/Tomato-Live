package com.tomato.live.dispatch.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "delivery_offers")
public class DeliveryOffer {

    @Id
    private UUID id;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "rider_id", nullable = false)
    private UUID riderId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private OfferStatus status;

    @Column(name = "distance_km")
    private Double distanceKm;

    @Column(name = "surge_score")
    private Double surgeScore;

    @Column(name = "offered_at", nullable = false)
    private Instant offeredAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "responded_at")
    private Instant respondedAt;

    @Version
    private long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected DeliveryOffer() {}

    public DeliveryOffer(UUID id, UUID orderId, UUID riderId, Double distanceKm, Double surgeScore, Instant offeredAt, Instant expiresAt) {
        this.id = id;
        this.orderId = orderId;
        this.riderId = riderId;
        this.status = OfferStatus.PENDING;
        this.distanceKm = distanceKm;
        this.surgeScore = surgeScore;
        this.offeredAt = offeredAt;
        this.expiresAt = expiresAt;
        this.createdAt = offeredAt;
        this.updatedAt = offeredAt;
    }

    @PreUpdate
    public void preUpdate() { this.updatedAt = Instant.now(); }

    public UUID getId() { return id; }
    public UUID getOrderId() { return orderId; }
    public UUID getRiderId() { return riderId; }
    public OfferStatus getStatus() { return status; }
    public Double getDistanceKm() { return distanceKm; }
    public Double getSurgeScore() { return surgeScore; }
    public Instant getOfferedAt() { return offeredAt; }
    public Instant getExpiresAt() { return expiresAt; }
    public Instant getRespondedAt() { return respondedAt; }

    public void setStatus(OfferStatus status, Instant at) {
        this.status = status;
        this.respondedAt = at;
        this.updatedAt = at;
    }
}

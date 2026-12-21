package com.tomato.live.rider.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "riders")
public class Rider {

    @Id
    private UUID id;

    @Column(name = "user_id", nullable = false, unique = true)
    private UUID userId;

    @Column(name = "vehicle_type", nullable = false, length = 40)
    private String vehicleType = "BIKE";

    @Column(nullable = false)
    private int capacity;

    @Column(name = "active_orders", nullable = false)
    private int activeOrders = 0;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private RiderStatus status = RiderStatus.OFFLINE;

    @Column(name = "last_lat")
    private Double lastLat;

    @Column(name = "last_lng")
    private Double lastLng;

    @Column(name = "last_seen_at")
    private Instant lastSeenAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Rider() {}

    public Rider(UUID id, UUID userId, String vehicleType, int capacity, RiderStatus status) {
        this.id = id;
        this.userId = userId;
        this.vehicleType = vehicleType != null ? vehicleType : "BIKE";
        this.capacity = capacity;
        this.activeOrders = 0;
        this.status = status;
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    public void preUpdate() { this.updatedAt = Instant.now(); }

    public UUID getId() { return id; }
    public UUID getUserId() { return userId; }
    public String getVehicleType() { return vehicleType; }
    public int getCapacity() { return capacity; }
    public int getActiveOrders() { return activeOrders; }
    public RiderStatus getStatus() { return status; }
    public Double getLastLat() { return lastLat; }
    public Double getLastLng() { return lastLng; }
    public Instant getLastSeenAt() { return lastSeenAt; }

    public void setStatus(RiderStatus status) { this.status = status; }
    public void setLastLocation(double lat, double lng, Instant seenAt) {
        this.lastLat = lat;
        this.lastLng = lng;
        this.lastSeenAt = seenAt;
    }

    public int remainingCapacity() {
        return Math.max(0, capacity - activeOrders);
    }
}

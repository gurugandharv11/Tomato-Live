package com.tomato.live.order.entity;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "orders", uniqueConstraints = {
        @UniqueConstraint(name = "uq_orders_customer_idempotency", columnNames = {"customer_id", "idempotency_key"})
})
public class Order {

    @Id
    private UUID id;

    @Column(name = "customer_id", nullable = false)
    private UUID customerId;

    @Column(name = "restaurant_id", nullable = false)
    private UUID restaurantId;

    @Column(name = "assigned_rider_id")
    private UUID assignedRiderId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private OrderStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "payment_status", nullable = false, length = 32)
    private PaymentStatus paymentStatus = PaymentStatus.PENDING;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal total;

    @Column(name = "delivery_address", length = 500)
    private String deliveryAddress;

    @Column(name = "delivery_lat")
    private Double deliveryLat;

    @Column(name = "delivery_lng")
    private Double deliveryLng;

    @Column(name = "idempotency_key", nullable = false, length = 160)
    private String idempotencyKey;

    @Column(length = 500)
    private String notes;

    @Column(name = "placed_at", nullable = false)
    private Instant placedAt;

    @Column(name = "accepted_at")
    private Instant acceptedAt;

    @Column(name = "ready_at")
    private Instant readyAt;

    @Column(name = "picked_up_at")
    private Instant pickedUpAt;

    @Column(name = "delivered_at")
    private Instant deliveredAt;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    @Version
    private long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Order() {}

    public Order(UUID id,
                 UUID customerId,
                 UUID restaurantId,
                 BigDecimal total,
                 String deliveryAddress,
                 Double deliveryLat,
                 Double deliveryLng,
                 String idempotencyKey,
                 String notes) {
        this.id = id;
        this.customerId = customerId;
        this.restaurantId = restaurantId;
        this.status = OrderStatus.PLACED;
        this.paymentStatus = PaymentStatus.PENDING;
        this.total = total;
        this.deliveryAddress = deliveryAddress;
        this.deliveryLat = deliveryLat;
        this.deliveryLng = deliveryLng;
        this.idempotencyKey = idempotencyKey;
        this.notes = notes;
        Instant now = Instant.now();
        this.placedAt = now;
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    public void preUpdate() { this.updatedAt = Instant.now(); }

    public UUID getId() { return id; }
    public UUID getCustomerId() { return customerId; }
    public UUID getRestaurantId() { return restaurantId; }
    public UUID getAssignedRiderId() { return assignedRiderId; }
    public OrderStatus getStatus() { return status; }
    public PaymentStatus getPaymentStatus() { return paymentStatus; }
    public BigDecimal getTotal() { return total; }
    public String getDeliveryAddress() { return deliveryAddress; }
    public Double getDeliveryLat() { return deliveryLat; }
    public Double getDeliveryLng() { return deliveryLng; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public String getNotes() { return notes; }
    public Instant getPlacedAt() { return placedAt; }
    public Instant getAcceptedAt() { return acceptedAt; }
    public Instant getReadyAt() { return readyAt; }
    public Instant getPickedUpAt() { return pickedUpAt; }
    public Instant getDeliveredAt() { return deliveredAt; }
    public Instant getCancelledAt() { return cancelledAt; }
    public long getVersion() { return version; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    public void setPaymentStatus(PaymentStatus paymentStatus) { this.paymentStatus = paymentStatus; }
    public void setAssignedRiderId(UUID assignedRiderId) { this.assignedRiderId = assignedRiderId; }

    public void transitionTo(OrderStatus next, Instant at) {
        this.status = next;
        switch (next) {
            case ACCEPTED -> this.acceptedAt = at;
            case READY -> this.readyAt = at;
            case PICKED_UP -> this.pickedUpAt = at;
            case DELIVERED -> this.deliveredAt = at;
            case CANCELLED -> this.cancelledAt = at;
            default -> {}
        }
        this.updatedAt = at;
    }
}

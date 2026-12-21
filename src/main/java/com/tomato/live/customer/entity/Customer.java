package com.tomato.live.customer.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "customers")
public class Customer {

    @Id
    private UUID id;

    @Column(name = "user_id", nullable = false, unique = true)
    private UUID userId;

    @Column(length = 32)
    private String phone;

    @Column(name = "default_address", length = 500)
    private String defaultAddress;

    private Double lat;
    private Double lng;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Customer() {}

    public Customer(UUID id, UUID userId, String phone, String defaultAddress, Double lat, Double lng) {
        this.id = id;
        this.userId = userId;
        this.phone = phone;
        this.defaultAddress = defaultAddress;
        this.lat = lat;
        this.lng = lng;
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    public void preUpdate() { this.updatedAt = Instant.now(); }

    public UUID getId() { return id; }
    public UUID getUserId() { return userId; }
    public String getPhone() { return phone; }
    public String getDefaultAddress() { return defaultAddress; }
    public Double getLat() { return lat; }
    public Double getLng() { return lng; }
}

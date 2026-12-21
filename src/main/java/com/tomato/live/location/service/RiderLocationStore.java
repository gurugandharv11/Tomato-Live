package com.tomato.live.location.service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RiderLocationStore {
    void updateLocation(UUID riderId, double lat, double lng, Instant timestamp);
    Optional<RiderGeoPoint> getLocation(UUID riderId);
    List<NearbyRider> findNearby(double lat, double lng, double radiusKm, int limit);
    void removeRider(UUID riderId);
    List<UUID> findAndEvictStaleRiders(Duration maxAge, Instant now);
}

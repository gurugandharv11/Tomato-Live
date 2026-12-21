package com.tomato.live.location.service;

import java.time.Instant;
import java.util.UUID;

public record NearbyRider(
        UUID riderId,
        double lat,
        double lng,
        double distanceKm,
        Instant lastSeenAt
) {}

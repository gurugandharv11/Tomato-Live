package com.tomato.live.location.service;

import java.time.Instant;
import java.util.UUID;

public record RiderGeoPoint(
        UUID riderId,
        double lat,
        double lng,
        Instant lastSeenAt
) {}

package com.tomato.live.tracking.dto;

import java.time.Instant;
import java.util.UUID;

public record TrackingEvent(
        String orderId,
        String riderId,
        Double lat,
        Double lng,
        String status,
        Integer etaMinutes,
        Instant timestamp
) {
    public static TrackingEvent create(UUID orderId, UUID riderId, Double lat, Double lng, String status, Integer etaMinutes) {
        return new TrackingEvent(
                orderId.toString(),
                riderId != null ? riderId.toString() : null,
                lat,
                lng,
                status,
                etaMinutes,
                Instant.now()
        );
    }
}

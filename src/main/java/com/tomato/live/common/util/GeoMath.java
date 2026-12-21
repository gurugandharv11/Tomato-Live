package com.tomato.live.common.util;

import java.util.UUID;

public final class GeoMath {

    private static final double EARTH_RADIUS_KM = 6371.0088;

    private GeoMath() {}

    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }

    public static int estimateEtaMinutes(double distanceKm, double avgSpeedKmph, int handlingBufferMinutes) {
        if (distanceKm < 0 || avgSpeedKmph <= 0) {
            return handlingBufferMinutes;
        }
        double travelMinutes = (distanceKm / avgSpeedKmph) * 60.0;
        return Math.max(1, (int) Math.ceil(travelMinutes + handlingBufferMinutes));
    }

    public static UUID parseUuid(String raw, String fieldName) {
        try {
            return UUID.fromString(raw);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid UUID format for " + fieldName);
        }
    }
}

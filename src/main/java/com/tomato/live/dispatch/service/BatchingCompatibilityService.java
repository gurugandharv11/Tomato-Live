package com.tomato.live.dispatch.service;

import com.tomato.live.common.util.GeoMath;
import com.tomato.live.config.AppProperties;
import com.tomato.live.order.entity.Order;
import com.tomato.live.restaurant.entity.Restaurant;
import org.springframework.stereotype.Service;

/**
 * Evaluates real route compatibility for two-order batching (strictly max 2 active orders/rider).
 * Criteria:
 *  - Pickup locations within 2.0 km.
 *  - Drop-off locations within 3.5 km OR within 60 degrees heading from pickup.
 *  - Added delay to the existing customer is at most 8 minutes.
 *  - Missing coordinates strictly reject batching (never guess route compatibility).
 */
@Service
public class BatchingCompatibilityService {

    public static final int MAX_BATCH_SIZE = 2;
    public static final double MAX_PICKUP_DISTANCE_KM = 2.0;
    public static final double MAX_DROPOFF_DISTANCE_KM = 3.5;
    public static final double MAX_BEARING_DIFF_DEG = 60.0;
    public static final int MAX_ADDED_DELAY_MINUTES = 8;

    private final AppProperties.Dispatch dispatchProps;

    public BatchingCompatibilityService(AppProperties.Dispatch dispatchProps) {
        this.dispatchProps = dispatchProps;
    }

    public BatchDecision evaluate(Order existingOrder,
                                  Restaurant existingRest,
                                  Order candidateOrder,
                                  Restaurant candidateRest) {
        if (existingOrder == null || existingRest == null || candidateOrder == null || candidateRest == null) {
            return BatchDecision.incompatible("Missing order or restaurant records for batch check");
        }
        if (existingOrder.getDeliveryLat() == null || existingOrder.getDeliveryLng() == null
                || candidateOrder.getDeliveryLat() == null || candidateOrder.getDeliveryLng() == null) {
            return BatchDecision.incompatible("Missing drop-off coordinates; batching skipped");
        }

        double pickupDistKm = GeoMath.haversineKm(
                existingRest.getLat(), existingRest.getLng(),
                candidateRest.getLat(), candidateRest.getLng());
        if (pickupDistKm > MAX_PICKUP_DISTANCE_KM) {
            return BatchDecision.incompatible(
                    String.format("Pickups too far apart (%.2fkm > %.1fkm)", pickupDistKm, MAX_PICKUP_DISTANCE_KM));
        }

        double dropDistKm = GeoMath.haversineKm(
                existingOrder.getDeliveryLat(), existingOrder.getDeliveryLng(),
                candidateOrder.getDeliveryLat(), candidateOrder.getDeliveryLng());
        double bearingExisting = bearingDegrees(
                existingRest.getLat(), existingRest.getLng(),
                existingOrder.getDeliveryLat(), existingOrder.getDeliveryLng());
        double bearingCandidate = bearingDegrees(
                candidateRest.getLat(), candidateRest.getLng(),
                candidateOrder.getDeliveryLat(), candidateOrder.getDeliveryLng());
        double bearingDiff = angularDifference(bearingExisting, bearingCandidate);

        if (dropDistKm > MAX_DROPOFF_DISTANCE_KM && bearingDiff > MAX_BEARING_DIFF_DEG) {
            return BatchDecision.incompatible(
                    String.format("Drop-offs diverge (dist=%.2fkm, angle=%.0f deg)", dropDistKm, bearingDiff));
        }

        // Estimate extra detour delay added to the existing order if second pickup is inserted
        double speed = Math.max(5.0, dispatchProps.avgSpeedKmph());
        double directKm = GeoMath.haversineKm(
                existingRest.getLat(), existingRest.getLng(),
                existingOrder.getDeliveryLat(), existingOrder.getDeliveryLng());
        double detourKm = pickupDistKm + GeoMath.haversineKm(
                candidateRest.getLat(), candidateRest.getLng(),
                existingOrder.getDeliveryLat(), existingOrder.getDeliveryLng());
        double extraKm = Math.max(0.0, detourKm - directKm);
        int extraMinutes = GeoMath.estimateEtaMinutes(extraKm, speed, pickupDistKm > 0.05 ? 2 : 0);
        if (extraMinutes > MAX_ADDED_DELAY_MINUTES) {
            return BatchDecision.incompatible(
                    String.format("Added customer delay (%d min) exceeds %d min limit", extraMinutes, MAX_ADDED_DELAY_MINUTES));
        }

        return BatchDecision.compatible(
                String.format("Compatible 2-order batch (pickup=%.2fkm, drop=%.2fkm, angle=%.0f deg, +%d min)",
                        pickupDistKm, dropDistKm, bearingDiff, extraMinutes),
                extraMinutes);
    }

    public double computeEffectiveSearchRadiusKm(double surgeMultiplier) {
        double base = dispatchProps.searchRadiusKm();
        if (surgeMultiplier <= 1.0) {
            return base;
        }
        return Math.min(25.0, Math.round(base * Math.min(surgeMultiplier, 2.0) * 100.0) / 100.0);
    }

    private double bearingDegrees(double lat1, double lng1, double lat2, double lng2) {
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);
        double dLng = Math.toRadians(lng2 - lng1);
        double y = Math.sin(dLng) * Math.cos(rLat2);
        double x = Math.cos(rLat1) * Math.sin(rLat2) - Math.sin(rLat1) * Math.cos(rLat2) * Math.cos(dLng);
        return (Math.toDegrees(Math.atan2(y, x)) + 360.0) % 360.0;
    }

    private double angularDifference(double a, double b) {
        double diff = Math.abs(a - b) % 360.0;
        return diff > 180.0 ? 360.0 - diff : diff;
    }

    public record BatchDecision(boolean compatible, String reason, int addedDelayMinutes) {
        public static BatchDecision compatible(String reason, int addedDelayMinutes) {
            return new BatchDecision(true, reason, addedDelayMinutes);
        }
        public static BatchDecision incompatible(String reason) {
            return new BatchDecision(false, reason, 0);
        }
    }
}

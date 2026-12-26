package com.tomato.live.tracking.service;

import com.tomato.live.common.util.GeoMath;
import com.tomato.live.config.AppProperties;
import com.tomato.live.location.service.RiderGeoPoint;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.tracking.dto.TrackingEvent;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Computes sensible, non-fabricated ETAs using actual rider coordinates (when available),
 * restaurant coordinates, customer delivery coordinates, and any earlier active stops
 * assigned to the same rider (multi-order stop sequencing).
 */
@Service
public class EtaService {

    private static final List<OrderStatus> ACTIVE_STATUSES = List.of(OrderStatus.READY, OrderStatus.PICKED_UP);

    private final RiderLocationStore locationStore;
    private final RestaurantRepository restaurantRepository;
    private final OrderRepository orderRepository;
    private final AppProperties.Dispatch dispatchProps;

    public EtaService(RiderLocationStore locationStore,
                      RestaurantRepository restaurantRepository,
                      OrderRepository orderRepository,
                      AppProperties.Dispatch dispatchProps) {
        this.locationStore = locationStore;
        this.restaurantRepository = restaurantRepository;
        this.orderRepository = orderRepository;
        this.dispatchProps = dispatchProps;
    }

    public TrackingEvent buildSnapshot(Order order) {
        UUID riderId = order.getAssignedRiderId();
        Double lat = null;
        Double lng = null;

        if (riderId != null) {
            Optional<RiderGeoPoint> point = locationStore.getLocation(riderId);
            if (point.isPresent()) {
                lat = point.get().lat();
                lng = point.get().lng();
            }
        }

        Integer eta = calculateEtaMinutes(order, lat, lng);
        return TrackingEvent.create(order.getId(), riderId, lat, lng, order.getStatus().name(), eta);
    }

    public Integer calculateEtaMinutes(Order order, Double riderLat, Double riderLng) {
        if (order.getAssignedRiderId() != null && !order.getStatus().isTerminal()) {
            List<Order> activeOrders = orderRepository.findByAssignedRiderIdAndStatusInOrderByCreatedAtAsc(
                    order.getAssignedRiderId(), ACTIVE_STATUSES);
            return calculateEtaMinutes(order, riderLat, riderLng, activeOrders);
        }
        return calculateEtaMinutes(order, riderLat, riderLng, List.of(order));
    }

    /**
     * Calculates ETA accounting for any earlier active orders carried by the same rider.
     * Earlier stops (PICKED_UP first, then READY in creation order) are traversed before
     * the target order so later customers see realistic cumulative travel + handoff times.
     */
    public Integer calculateEtaMinutes(Order targetOrder,
                                       Double riderLat,
                                       Double riderLng,
                                       List<Order> riderActiveOrders) {
        if (targetOrder.getStatus() == OrderStatus.DELIVERED) return 0;
        if (targetOrder.getStatus() == OrderStatus.CANCELLED) return null;

        double speed = dispatchProps.avgSpeedKmph();
        Optional<Restaurant> targetRestaurantOpt = restaurantRepository.findById(targetOrder.getRestaurantId());
        Double destLat = targetOrder.getDeliveryLat();
        Double destLng = targetOrder.getDeliveryLng();

        // Live rider coordinates available: walk sequential stops
        if (riderLat != null && riderLng != null && destLat != null && destLng != null) {
            double curLat = riderLat;
            double curLng = riderLng;
            double totalKm = 0.0;
            int bufferMins = 0;

            List<Order> ordered = (riderActiveOrders == null || riderActiveOrders.isEmpty())
                    ? List.of(targetOrder)
                    : riderActiveOrders.stream()
                        .filter(o -> !o.getStatus().isTerminal())
                        .sorted((a, b) -> {
                            int prioA = a.getStatus() == OrderStatus.PICKED_UP ? 0 : 1;
                            int prioB = b.getStatus() == OrderStatus.PICKED_UP ? 0 : 1;
                            if (prioA != prioB) return Integer.compare(prioA, prioB);
                            return a.getPlacedAt().compareTo(b.getPlacedAt());
                        })
                        .toList();

            boolean targetReached = false;
            for (Order stop : ordered) {
                boolean isTarget = stop.getId().equals(targetOrder.getId());
                if (stop.getStatus() != OrderStatus.PICKED_UP) {
                    Optional<Restaurant> restOpt = isTarget
                            ? targetRestaurantOpt
                            : restaurantRepository.findById(stop.getRestaurantId());
                    if (restOpt.isPresent()) {
                        Restaurant rest = restOpt.get();
                        totalKm += GeoMath.haversineKm(curLat, curLng, rest.getLat(), rest.getLng());
                        curLat = rest.getLat();
                        curLng = rest.getLng();
                        bufferMins += stop.getStatus() == OrderStatus.READY ? 3 : 10;
                    }
                }
                if (stop.getDeliveryLat() != null && stop.getDeliveryLng() != null) {
                    totalKm += GeoMath.haversineKm(curLat, curLng, stop.getDeliveryLat(), stop.getDeliveryLng());
                    curLat = stop.getDeliveryLat();
                    curLng = stop.getDeliveryLng();
                    bufferMins += 2; // stop handoff buffer
                }
                if (isTarget) {
                    targetReached = true;
                    break;
                }
            }

            if (!targetReached) {
                if (targetOrder.getStatus() != OrderStatus.PICKED_UP && targetRestaurantOpt.isPresent()) {
                    Restaurant r = targetRestaurantOpt.get();
                    totalKm += GeoMath.haversineKm(curLat, curLng, r.getLat(), r.getLng());
                    curLat = r.getLat();
                    curLng = r.getLng();
                    bufferMins += targetOrder.getStatus() == OrderStatus.READY ? 3 : 10;
                }
                totalKm += GeoMath.haversineKm(curLat, curLng, destLat, destLng);
                bufferMins += 2;
            }

            return GeoMath.estimateEtaMinutes(totalKm, speed, bufferMins);
        }

        // Without live rider coordinates, estimate from restaurant -> customer only if coords exist
        if (targetRestaurantOpt.isPresent() && destLat != null && destLng != null) {
            Restaurant r = targetRestaurantOpt.get();
            double dist = GeoMath.haversineKm(r.getLat(), r.getLng(), destLat, destLng);
            int stageBuffer = switch (targetOrder.getStatus()) {
                case PLACED -> 18;
                case ACCEPTED -> 14;
                case READY -> 8;
                case PICKED_UP -> 4;
                default -> 0;
            };
            return GeoMath.estimateEtaMinutes(dist, speed, stageBuffer);
        }

        return null;
    }
}

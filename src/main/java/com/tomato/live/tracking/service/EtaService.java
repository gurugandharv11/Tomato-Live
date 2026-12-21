package com.tomato.live.tracking.service;

import com.tomato.live.common.util.GeoMath;
import com.tomato.live.config.AppProperties;
import com.tomato.live.location.service.RiderGeoPoint;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.tracking.dto.TrackingEvent;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/**
 * Computes sensible, non-fabricated ETAs using actual rider coordinates (when available),
 * restaurant coordinates, and customer delivery coordinates.
 */
@Service
public class EtaService {

    private final RiderLocationStore locationStore;
    private final RestaurantRepository restaurantRepository;
    private final AppProperties.Dispatch dispatchProps;

    public EtaService(RiderLocationStore locationStore,
                      RestaurantRepository restaurantRepository,
                      AppProperties.Dispatch dispatchProps) {
        this.locationStore = locationStore;
        this.restaurantRepository = restaurantRepository;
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
        if (order.getStatus() == OrderStatus.DELIVERED) return 0;
        if (order.getStatus() == OrderStatus.CANCELLED) return null;

        double speed = dispatchProps.avgSpeedKmph();
        Optional<Restaurant> restaurantOpt = restaurantRepository.findById(order.getRestaurantId());
        Double destLat = order.getDeliveryLat();
        Double destLng = order.getDeliveryLng();

        // If rider coordinates exist, compute remaining route distance accurately
        if (riderLat != null && riderLng != null && destLat != null && destLng != null) {
            if (order.getStatus() == OrderStatus.PICKED_UP) {
                double dist = GeoMath.haversineKm(riderLat, riderLng, destLat, destLng);
                return GeoMath.estimateEtaMinutes(dist, speed, 2);
            }
            if (restaurantOpt.isPresent()) {
                Restaurant r = restaurantOpt.get();
                double toRestaurant = GeoMath.haversineKm(riderLat, riderLng, r.getLat(), r.getLng());
                double toCustomer = GeoMath.haversineKm(r.getLat(), r.getLng(), destLat, destLng);
                int prepBuffer = order.getStatus() == OrderStatus.READY ? 3 : 10;
                return GeoMath.estimateEtaMinutes(toRestaurant + toCustomer, speed, prepBuffer);
            }
        }

        // Without live rider coordinates, estimate from restaurant -> customer only if coords exist
        if (restaurantOpt.isPresent() && destLat != null && destLng != null) {
            Restaurant r = restaurantOpt.get();
            double dist = GeoMath.haversineKm(r.getLat(), r.getLng(), destLat, destLng);
            int stageBuffer = switch (order.getStatus()) {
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

package com.tomato.live.location.service;

import com.tomato.live.common.exception.ApiException;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.rider.entity.Rider;
import com.tomato.live.rider.entity.RiderStatus;
import com.tomato.live.rider.repository.RiderRepository;
import com.tomato.live.security.UserPrincipal;
import com.tomato.live.tracking.dto.TrackingEvent;
import com.tomato.live.tracking.service.EtaService;
import com.tomato.live.tracking.service.TrackingEventBus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class RiderLocationService {

    private final RiderRepository riderRepository;
    private final RiderLocationStore locationStore;
    private final OrderRepository orderRepository;
    private final EtaService etaService;
    private final TrackingEventBus trackingEventBus;

    public RiderLocationService(RiderRepository riderRepository,
                                RiderLocationStore locationStore,
                                OrderRepository orderRepository,
                                EtaService etaService,
                                TrackingEventBus trackingEventBus) {
        this.riderRepository = riderRepository;
        this.locationStore = locationStore;
        this.orderRepository = orderRepository;
        this.etaService = etaService;
        this.trackingEventBus = trackingEventBus;
    }

    /**
     * Writes every location ping directly to Redis GEO + last-seen ZSET.
     * Writes to PostgreSQL ONLY on state transition from OFFLINE -> ONLINE (avoids write amplification).
     */
    @Transactional
    public Map<String, Object> recordLocation(UUID riderId, double lat, double lng, UserPrincipal principal) {
        Rider rider = riderRepository.findById(riderId)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found"));

        boolean isAdmin = principal.role().name().equals("ADMIN");
        if (!isAdmin && !rider.getUserId().equals(principal.userId())) {
            throw ApiException.forbidden("RIDER_OWNERSHIP_DENIED", "Riders may only update their own location");
        }

        Instant now = Instant.now();
        // Fast path: write to Redis GEO + last-seen hash/zset
        locationStore.updateLocation(riderId, lat, lng, now);

        // Transition DB status only if rider was previously OFFLINE (so every 5s ping doesn't hit Postgres!)
        if (rider.getStatus() == RiderStatus.OFFLINE) {
            riderRepository.markOnlineWithSnapshot(riderId, lat, lng, now);
        }

        // Publish SSE live tracking updates for any active orders assigned to this rider
        List<Order> assignedOrders = orderRepository.findByAssignedRiderIdOrderByCreatedAtDesc(riderId);
        for (Order order : assignedOrders) {
            if (!order.getStatus().isTerminal()) {
                Integer eta = etaService.calculateEtaMinutes(order, lat, lng);
                TrackingEvent event = TrackingEvent.create(order.getId(), riderId, lat, lng, order.getStatus().name(), eta);
                trackingEventBus.publish(event);
            }
        }

        return Map.of(
                "riderId", riderId.toString(),
                "lat", lat,
                "lng", lng,
                "status", rider.getStatus() == RiderStatus.OFFLINE ? RiderStatus.ONLINE.name() : rider.getStatus().name(),
                "timestamp", now.toString()
        );
    }
}

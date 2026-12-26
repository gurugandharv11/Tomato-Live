package com.tomato.live.location.service;

import com.tomato.live.common.exception.ApiException;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.rider.entity.Rider;
import com.tomato.live.rider.entity.RiderStatus;
import com.tomato.live.rider.repository.RiderRepository;
import com.tomato.live.security.UserPrincipal;
import com.tomato.live.tracking.dto.TrackingEvent;
import com.tomato.live.tracking.service.EtaService;
import com.tomato.live.tracking.service.TrackingEventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class RiderLocationService {

    private static final Logger log = LoggerFactory.getLogger(RiderLocationService.class);
    private static final long RIDER_CACHE_TTL_MS = 30_000L;
    private static final List<OrderStatus> ACTIVE_STATUSES = List.of(OrderStatus.READY, OrderStatus.PICKED_UP);

    private final RiderRepository riderRepository;
    private final RiderLocationStore locationStore;
    private final OrderRepository orderRepository;
    private final EtaService etaService;
    private final TrackingEventBus trackingEventBus;
    private final Map<UUID, CachedRiderMeta> riderMetaCache = new ConcurrentHashMap<>();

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
     * Writes every 5-second location ping directly to Redis GEO + last-seen ZSET (atomic Lua).
     * Caches rider ownership/status metadata for 30s and queries ONLY active (READY/PICKED_UP) orders,
     * eliminating unnecessary PostgreSQL reads of rider rows and historical delivered orders.
     */
    public Map<String, Object> recordLocation(UUID riderId, double lat, double lng, UserPrincipal principal) {
        CachedRiderMeta meta = getCachedRiderMeta(riderId);

        boolean isAdmin = principal.role().name().equals("ADMIN");
        if (!isAdmin && !meta.userId().equals(principal.userId())) {
            throw ApiException.forbidden("RIDER_OWNERSHIP_DENIED", "Riders may only update their own location");
        }

        Instant now = Instant.now();
        boolean redisUpdated = true;
        try {
            locationStore.updateLocation(riderId, lat, lng, now);
        } catch (Exception ex) {
            redisUpdated = false;
            log.warn("Redis location update failed for rider {}: {}", riderId, ex.getMessage());
        }

        RiderStatus currentStatus = meta.status();
        // Transition DB status only if rider was previously OFFLINE (so every 5s ping doesn't hit Postgres)
        if (currentStatus == RiderStatus.OFFLINE) {
            riderRepository.markOnlineWithSnapshot(riderId, lat, lng, now);
            currentStatus = RiderStatus.ONLINE;
            riderMetaCache.put(riderId, new CachedRiderMeta(meta.userId(), RiderStatus.ONLINE, now.toEpochMilli() + RIDER_CACHE_TTL_MS));
        }

        // Query ONLY active orders (never load historical DELIVERED/CANCELLED orders on 5s pings)
        List<Order> activeOrders = orderRepository.findByAssignedRiderIdAndStatusInOrderByCreatedAtAsc(riderId, ACTIVE_STATUSES);
        for (Order order : activeOrders) {
            Integer eta = etaService.calculateEtaMinutes(order, lat, lng, activeOrders);
            TrackingEvent event = TrackingEvent.create(order.getId(), riderId, lat, lng, order.getStatus().name(), eta);
            trackingEventBus.publish(event);
        }

        return Map.of(
                "riderId", riderId.toString(),
                "lat", lat,
                "lng", lng,
                "status", currentStatus.name(),
                "storedInRedis", redisUpdated,
                "timestamp", now.toString()
        );
    }

    public void evictCache(UUID riderId) {
        riderMetaCache.remove(riderId);
    }

    private CachedRiderMeta getCachedRiderMeta(UUID riderId) {
        long nowMs = System.currentTimeMillis();
        CachedRiderMeta cached = riderMetaCache.get(riderId);
        if (cached != null && cached.expiresAtMs() > nowMs) {
            return cached;
        }
        Rider rider = riderRepository.findById(riderId)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found"));
        CachedRiderMeta fresh = new CachedRiderMeta(rider.getUserId(), rider.getStatus(), nowMs + RIDER_CACHE_TTL_MS);
        riderMetaCache.put(riderId, fresh);
        return fresh;
    }

    private record CachedRiderMeta(UUID userId, RiderStatus status, long expiresAtMs) {}
}

package com.tomato.live;

import com.tomato.live.common.util.GeoMath;
import com.tomato.live.dispatch.service.DispatchStreamPublisher;
import com.tomato.live.location.service.NearbyRider;
import com.tomato.live.location.service.RiderGeoPoint;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.tracking.dto.TrackingEvent;
import com.tomato.live.tracking.service.TrackingEventBus;
import com.tomato.live.tracking.service.TrackingSseService;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-memory test doubles for Redis GEO, Redis Streams, and Redis Pub/Sub.
 * Strictly scoped to src/test so production keeps pure Redis implementations.
 */
@TestConfiguration
public class TestRedisAdapters {

    @Bean
    @Primary
    public InMemoryRiderLocationStore inMemoryRiderLocationStore() {
        return new InMemoryRiderLocationStore();
    }

    @Bean
    @Primary
    public InMemoryDispatchStreamPublisher inMemoryDispatchStreamPublisher() {
        return new InMemoryDispatchStreamPublisher();
    }

    @Bean
    @Primary
    public TrackingEventBus inMemoryTrackingEventBus(TrackingSseService sseService) {
        return new InMemoryTrackingEventBus(sseService);
    }

    public static class InMemoryRiderLocationStore implements RiderLocationStore {
        private final Map<UUID, RiderGeoPoint> points = new ConcurrentHashMap<>();

        @Override
        public void updateLocation(UUID riderId, double lat, double lng, Instant timestamp) {
            points.put(riderId, new RiderGeoPoint(riderId, lat, lng, timestamp));
        }

        @Override
        public Optional<RiderGeoPoint> getLocation(UUID riderId) {
            return Optional.ofNullable(points.get(riderId));
        }

        @Override
        public List<NearbyRider> findNearby(double lat, double lng, double radiusKm, int limit) {
            return points.values().stream()
                    .map(p -> new NearbyRider(p.riderId(), p.lat(), p.lng(),
                            GeoMath.haversineKm(lat, lng, p.lat(), p.lng()), p.lastSeenAt()))
                    .filter(n -> n.distanceKm() <= radiusKm)
                    .sorted(Comparator.comparingDouble(NearbyRider::distanceKm))
                    .limit(limit)
                    .toList();
        }

        @Override
        public void removeRider(UUID riderId) {
            points.remove(riderId);
        }

        @Override
        public List<UUID> findAndEvictStaleRiders(Duration maxAge, Instant now) {
            Instant cutoff = now.minus(maxAge);
            List<UUID> evicted = new ArrayList<>();
            points.entrySet().removeIf(e -> {
                if (e.getValue().lastSeenAt().isBefore(cutoff)) {
                    evicted.add(e.getKey());
                    return true;
                }
                return false;
            });
            return evicted;
        }

        public void clear() {
            points.clear();
        }
    }

    public static class InMemoryDispatchStreamPublisher implements DispatchStreamPublisher {
        private final List<UUID> publishedOrderIds = new CopyOnWriteArrayList<>();

        @Override
        public void publishOrderReady(UUID orderId, UUID dispatchEventId) {
            publishedOrderIds.add(orderId);
        }

        public List<UUID> getPublishedOrderIds() {
            return publishedOrderIds;
        }

        public void clear() {
            publishedOrderIds.clear();
        }
    }

    public static class InMemoryTrackingEventBus implements TrackingEventBus {
        private final TrackingSseService sseService;
        private final List<TrackingEvent> events = new CopyOnWriteArrayList<>();

        public InMemoryTrackingEventBus(TrackingSseService sseService) {
            this.sseService = sseService;
        }

        @Override
        public void publish(TrackingEvent event) {
            events.add(event);
            sseService.broadcastLocal(event);
        }

        public List<TrackingEvent> getEvents() {
            return events;
        }
    }
}

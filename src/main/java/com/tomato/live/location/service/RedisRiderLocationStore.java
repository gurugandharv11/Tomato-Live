package com.tomato.live.location.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Production Redis GEO implementation:
 * - tomato:riders:geo        (GEO set: member = riderId, lon/lat)
 * - tomato:riders:last_seen  (ZSET: member = riderId, score = epoch millis)
 * - tomato:riders:pos:{id}   (HASH: lat, lng, ts)
 *
 * Every 5-second ping updates Redis only — avoiding hot PostgreSQL write amplification.
 */
@Service
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true", matchIfMissing = true)
public class RedisRiderLocationStore implements RiderLocationStore {

    private static final Logger log = LoggerFactory.getLogger(RedisRiderLocationStore.class);
    static final String GEO_KEY = "tomato:riders:geo";
    static final String LAST_SEEN_KEY = "tomato:riders:last_seen";
    static final String POS_PREFIX = "tomato:riders:pos:";

    private final StringRedisTemplate redisTemplate;

    public RedisRiderLocationStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public void updateLocation(UUID riderId, double lat, double lng, Instant timestamp) {
        String member = riderId.toString();
        String posKey = POS_PREFIX + member;
        long incomingMillis = timestamp.toEpochMilli();

        // Out-of-order GPS ping protection: ignore older packets than last recorded timestamp
        Object existingTs = redisTemplate.opsForHash().get(posKey, "ts");
        if (existingTs != null) {
            try {
                if (incomingMillis < Long.parseLong(String.valueOf(existingTs))) {
                    log.debug("Dropped out-of-order GPS ping for rider {} ({} < {})", riderId, incomingMillis, existingTs);
                    return;
                }
            } catch (NumberFormatException ignored) {
                // Overwrite corrupted timestamp cleanly
            }
        }

        // Redis GEO uses (longitude, latitude) order
        redisTemplate.opsForGeo().add(GEO_KEY, new Point(lng, lat), member);
        redisTemplate.opsForZSet().add(LAST_SEEN_KEY, member, incomingMillis);
        Map<String, String> hash = new HashMap<>(4);
        hash.put("lat", Double.toString(lat));
        hash.put("lng", Double.toString(lng));
        hash.put("ts", Long.toString(incomingMillis));
        redisTemplate.opsForHash().putAll(posKey, hash);
        redisTemplate.expire(posKey, Duration.ofMinutes(15));
    }

    @Override
    public Optional<RiderGeoPoint> getLocation(UUID riderId) {
        String posKey = POS_PREFIX + riderId;
        Map<Object, Object> entries = redisTemplate.opsForHash().entries(posKey);
        if (entries == null || entries.isEmpty()) {
            return Optional.empty();
        }
        try {
            double lat = Double.parseDouble(String.valueOf(entries.get("lat")));
            double lng = Double.parseDouble(String.valueOf(entries.get("lng")));
            long ts = Long.parseLong(String.valueOf(entries.get("ts")));
            return Optional.of(new RiderGeoPoint(riderId, lat, lng, Instant.ofEpochMilli(ts)));
        } catch (Exception ex) {
            log.warn("Failed to parse Redis location hash for rider {}", riderId, ex);
            return Optional.empty();
        }
    }

    @Override
    public List<NearbyRider> findNearby(double lat, double lng, double radiusKm, int limit) {
        Circle area = new Circle(new Point(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS));
        RedisGeoCommands.GeoRadiusCommandArgs args = RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs()
                .includeDistance()
                .includeCoordinates()
                .sortAscending()
                .limit(limit);

        GeoResults<RedisGeoCommands.GeoLocation<String>> results =
                redisTemplate.opsForGeo().radius(GEO_KEY, area, args);
        if (results == null) {
            return List.of();
        }

        List<NearbyRider> nearby = new ArrayList<>();
        for (var result : results.getContent()) {
            String member = result.getContent().getName();
            Point point = result.getContent().getPoint();
            double distanceKm = result.getDistance() != null ? result.getDistance().getValue() : 0.0;
            try {
                UUID riderId = UUID.fromString(member);
                Double score = redisTemplate.opsForZSet().score(LAST_SEEN_KEY, member);
                Instant seenAt = score != null ? Instant.ofEpochMilli(score.longValue()) : null;
                nearby.add(new NearbyRider(riderId, point.getY(), point.getX(), distanceKm, seenAt));
            } catch (IllegalArgumentException ignored) {
                // Skip malformed member
            }
        }
        return nearby;
    }

    @Override
    public void removeRider(UUID riderId) {
        String member = riderId.toString();
        redisTemplate.opsForGeo().remove(GEO_KEY, member);
        redisTemplate.opsForZSet().remove(LAST_SEEN_KEY, member);
        redisTemplate.delete(POS_PREFIX + member);
    }

    @Override
    public List<UUID> findAndEvictStaleRiders(Duration maxAge, Instant now) {
        long cutoffMillis = now.minus(maxAge).toEpochMilli();
        Set<String> stale = redisTemplate.opsForZSet().rangeByScore(LAST_SEEN_KEY, Double.NEGATIVE_INFINITY, cutoffMillis);
        if (stale == null || stale.isEmpty()) {
            return List.of();
        }
        List<UUID> evicted = new ArrayList<>(stale.size());
        for (String member : stale) {
            try {
                UUID riderId = UUID.fromString(member);
                redisTemplate.opsForGeo().remove(GEO_KEY, member);
                redisTemplate.opsForZSet().remove(LAST_SEEN_KEY, member);
                evicted.add(riderId);
            } catch (IllegalArgumentException ignored) {
                redisTemplate.opsForZSet().remove(LAST_SEEN_KEY, member);
            }
        }
        return evicted;
    }
}

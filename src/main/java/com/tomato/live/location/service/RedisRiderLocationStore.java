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
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Production Redis GEO implementation with atomic Lua scripts:
 * - tomato:riders:geo        (GEO set: member = riderId, lon/lat)
 * - tomato:riders:last_seen  (ZSET: member = riderId, score = epoch millis)
 * - tomato:riders:pos:{id}   (HASH: lat, lng, ts)
 *
 * Uses atomic Lua scripts for:
 * 1. Out-of-order-safe GPS updates (single round-trip; older pings never overwrite newer ones).
 * 2. Atomic stale-rider eviction (re-checks ZSCORE <= cutoff before removing from GEO/ZSET/HASH).
 */
@Service
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true", matchIfMissing = true)
public class RedisRiderLocationStore implements RiderLocationStore {

    private static final Logger log = LoggerFactory.getLogger(RedisRiderLocationStore.class);
    static final String GEO_KEY = "tomato:riders:geo";
    static final String LAST_SEEN_KEY = "tomato:riders:last_seen";
    static final String POS_PREFIX = "tomato:riders:pos:";
    private static final long POS_TTL_SECONDS = 900L; // 15 min

    /**
     * KEYS: [1]=GEO_KEY, [2]=LAST_SEEN_KEY, [3]=POS_KEY
     * ARGV: [1]=member, [2]=lng, [3]=lat, [4]=tsMillis, [5]=ttlSeconds
     * Returns 1 if updated, 0 if dropped as out-of-order.
     */
    private static final DefaultRedisScript<Long> ATOMIC_UPDATE_SCRIPT = new DefaultRedisScript<>("""
            local existing = redis.call('HGET', KEYS[3], 'ts')
            local incoming = tonumber(ARGV[4])
            if existing then
              local prev = tonumber(existing)
              if prev and incoming < prev then
                return 0
              end
            end
            redis.call('GEOADD', KEYS[1], tonumber(ARGV[2]), tonumber(ARGV[3]), ARGV[1])
            redis.call('ZADD', KEYS[2], incoming, ARGV[1])
            redis.call('HSET', KEYS[3], 'lat', ARGV[3], 'lng', ARGV[2], 'ts', ARGV[4])
            redis.call('EXPIRE', KEYS[3], tonumber(ARGV[5]))
            return 1
            """, Long.class);

    /**
     * KEYS: [1]=GEO_KEY, [2]=LAST_SEEN_KEY
     * ARGV: [1]=cutoffMillis, [2]=posPrefix
     * Atomically evicts only members whose ZSCORE is still <= cutoffMillis.
     */
    private static final DefaultRedisScript<List> ATOMIC_EVICT_STALE_SCRIPT = new DefaultRedisScript<>("""
            local cutoff = tonumber(ARGV[1])
            local stale = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', cutoff)
            local evicted = {}
            for _, member in ipairs(stale) do
              local score = tonumber(redis.call('ZSCORE', KEYS[2], member))
              if score and score <= cutoff then
                redis.call('ZREM', KEYS[2], member)
                redis.call('ZREM', KEYS[1], member)
                redis.call('DEL', ARGV[2] .. member)
                table.insert(evicted, member)
              end
            end
            return evicted
            """, List.class);

    private final StringRedisTemplate redisTemplate;

    public RedisRiderLocationStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public void updateLocation(UUID riderId, double lat, double lng, Instant timestamp) {
        String member = riderId.toString();
        String posKey = POS_PREFIX + member;
        long incomingMillis = timestamp.toEpochMilli();

        Long applied = redisTemplate.execute(
                ATOMIC_UPDATE_SCRIPT,
                List.of(GEO_KEY, LAST_SEEN_KEY, posKey),
                member,
                Double.toString(lng),
                Double.toString(lat),
                Long.toString(incomingMillis),
                Long.toString(POS_TTL_SECONDS)
        );
        if (applied != null && applied == 0L) {
            log.debug("Dropped out-of-order GPS ping for rider {} (ts={})", riderId, incomingMillis);
        }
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
        if (results == null || results.getContent().isEmpty()) {
            return List.of();
        }

        List<String> members = new ArrayList<>(results.getContent().size());
        for (var result : results.getContent()) {
            members.add(result.getContent().getName());
        }

        // Batch ZSCORE lookups via pipeline (single round-trip instead of N sequential calls)
        byte[] lastSeenKeyBytes = LAST_SEEN_KEY.getBytes(StandardCharsets.UTF_8);
        List<Object> scores = redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
            for (String member : members) {
                connection.zSetCommands().zScore(lastSeenKeyBytes, member.getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });

        List<NearbyRider> nearby = new ArrayList<>(results.getContent().size());
        int idx = 0;
        for (var result : results.getContent()) {
            String member = result.getContent().getName();
            Point point = result.getContent().getPoint();
            double distanceKm = result.getDistance() != null ? result.getDistance().getValue() : 0.0;
            Object rawScore = (scores != null && idx < scores.size()) ? scores.get(idx) : null;
            idx++;
            try {
                UUID riderId = UUID.fromString(member);
                Instant seenAt = rawScore instanceof Number n ? Instant.ofEpochMilli(n.longValue()) : null;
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
    @SuppressWarnings("unchecked")
    public List<UUID> findAndEvictStaleRiders(Duration maxAge, Instant now) {
        long cutoffMillis = now.minus(maxAge).toEpochMilli();
        List<Object> rawEvicted = redisTemplate.execute(
                ATOMIC_EVICT_STALE_SCRIPT,
                List.of(GEO_KEY, LAST_SEEN_KEY),
                Long.toString(cutoffMillis),
                POS_PREFIX
        );
        if (rawEvicted == null || rawEvicted.isEmpty()) {
            return List.of();
        }
        List<UUID> evicted = new ArrayList<>(rawEvicted.size());
        for (Object item : rawEvicted) {
            try {
                evicted.add(UUID.fromString(String.valueOf(item)));
            } catch (IllegalArgumentException ignored) {
                // Already removed from Redis
            }
        }
        return evicted;
    }
}

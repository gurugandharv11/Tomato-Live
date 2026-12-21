package com.tomato.live.dispatch.service;

import com.tomato.live.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true", matchIfMissing = true)
public class RedisDispatchStreamPublisher implements DispatchStreamPublisher {

    private static final Logger log = LoggerFactory.getLogger(RedisDispatchStreamPublisher.class);
    private final StringRedisTemplate redisTemplate;
    private final AppProperties.Dispatch dispatchProps;

    public RedisDispatchStreamPublisher(StringRedisTemplate redisTemplate, AppProperties.Dispatch dispatchProps) {
        this.redisTemplate = redisTemplate;
        this.dispatchProps = dispatchProps;
    }

    @Override
    public void publishOrderReady(UUID orderId, UUID dispatchEventId) {
        try {
            Map<String, String> payload = Map.of(
                    "orderId", orderId.toString(),
                    "eventId", dispatchEventId.toString(),
                    "publishedAt", Instant.now().toString()
            );
            var record = StreamRecords.string(payload).withStreamKey(dispatchProps.streamKey());
            redisTemplate.opsForStream().add(record);
            log.info("Published dispatch event to Redis Stream {} orderId={}", dispatchProps.streamKey(), orderId);
        } catch (Exception ex) {
            log.error("Failed to publish orderId={} to Redis Stream {}", orderId, dispatchProps.streamKey(), ex);
            throw ex;
        }
    }
}

package com.tomato.live.tracking.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.tracking.dto.TrackingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;

@Service
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true", matchIfMissing = true)
public class RedisTrackingEventBus implements TrackingEventBus, MessageListener {

    private static final Logger log = LoggerFactory.getLogger(RedisTrackingEventBus.class);
    public static final String CHANNEL = "tomato:tracking:events";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final TrackingSseService sseService;

    public RedisTrackingEventBus(StringRedisTemplate redisTemplate,
                                 ObjectMapper objectMapper,
                                 TrackingSseService sseService) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.sseService = sseService;
    }

    @Override
    public void publish(TrackingEvent event) {
        try {
            String json = objectMapper.writeValueAsString(event);
            redisTemplate.convertAndSend(CHANNEL, json);
        } catch (Exception ex) {
            log.warn("Redis Pub/Sub publish failed for order {}, delivering locally: {}", event.orderId(), ex.getMessage());
            sseService.broadcastLocal(event);
        }
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            String json = new String(message.getBody(), StandardCharsets.UTF_8);
            TrackingEvent event = objectMapper.readValue(json, TrackingEvent.class);
            sseService.broadcastLocal(event);
        } catch (Exception ex) {
            log.warn("Failed to decode tracking event from Redis Pub/Sub", ex);
        }
    }
}

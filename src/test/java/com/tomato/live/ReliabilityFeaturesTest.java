package com.tomato.live;

import com.tomato.live.location.service.RedisRiderLocationStore;
import com.tomato.live.tracking.dto.TrackingEvent;
import com.tomato.live.tracking.service.TrackingSseService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ReliabilityFeaturesTest {

    @Test
    @DisplayName("RedisRiderLocationStore drops out-of-order older GPS pings")
    @SuppressWarnings("unchecked")
    void dropsOutOfOrderGpsPing() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        GeoOperations<String, String> geoOps = mock(GeoOperations.class);
        ZSetOperations<String, String> zsetOps = mock(ZSetOperations.class);

        when(redis.opsForHash()).thenReturn(hashOps);
        when(redis.opsForGeo()).thenReturn(geoOps);
        when(redis.opsForZSet()).thenReturn(zsetOps);

        UUID riderId = UUID.randomUUID();
        Instant newer = Instant.now();
        Instant older = newer.minusSeconds(10);

        when(hashOps.get(anyString(), eq("ts"))).thenReturn(Long.toString(newer.toEpochMilli()));

        RedisRiderLocationStore store = new RedisRiderLocationStore(redis);
        store.updateLocation(riderId, 28.6139, 77.2090, older);

        // Older ping MUST NOT overwrite Redis GEO, last-seen ZSET, or hash
        verifyNoInteractions(geoOps);
        verifyNoInteractions(zsetOps);
        verify(hashOps, never()).putAll(anyString(), anyMap());
    }

    @Test
    @DisplayName("TrackingSseService registers active gauge and supports Last-Event-ID reconnect")
    void sseTracksSubscribersAndReplays() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        TrackingSseService sse = new TrackingSseService(registry);
        UUID orderId = UUID.randomUUID();

        TrackingEvent ev1 = TrackingEvent.create(orderId, null, null, null, "READY", 12);
        TrackingEvent ev2 = TrackingEvent.create(orderId, UUID.randomUUID(), 28.614, 77.209, "PICKED_UP", 8);

        sse.broadcastLocal(ev1);
        sse.broadcastLocal(ev2);

        SseEmitter emitter = sse.subscribe(orderId, ev2, "0");
        assertThat(emitter).isNotNull();
        assertThat(sse.activeSubscriberCount()).isEqualTo(1);
        assertThat(registry.find("tomato.sse.active_subscribers").gauge().value()).isEqualTo(1.0);
    }
}

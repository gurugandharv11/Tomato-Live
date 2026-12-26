package com.tomato.live;

import com.tomato.live.tracking.dto.TrackingEvent;
import com.tomato.live.tracking.service.TrackingSseService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class TrackingSseCleanupTest {

    @Test
    @DisplayName("Terminal DELIVERED/CANCELLED orders clear replay history after retention grace period")
    void clearsHistoryAfterTerminalStatus() throws Exception {
        // 1s terminal retention for deterministic fast test
        TrackingSseService sse = new TrackingSseService(new SimpleMeterRegistry(), 60, 1);
        UUID orderId = UUID.randomUUID();
        sse.broadcastLocal(TrackingEvent.create(orderId, UUID.randomUUID(), 28.61, 77.20, "PICKED_UP", 8));
        assertThat(sse.trackedHistoryOrderCount()).isEqualTo(1);

        sse.broadcastLocal(TrackingEvent.create(orderId, UUID.randomUUID(), 28.62, 77.21, "DELIVERED", 0));
        // Still kept briefly for immediate reconnect replay
        assertThat(sse.trackedHistoryOrderCount()).isEqualTo(1);

        Thread.sleep(1150);
        sse.cleanupExpiredHistory();
        assertThat(sse.trackedHistoryOrderCount()).isZero();
    }

    @Test
    @DisplayName("Non-terminal order replay history expires after replay TTL")
    void expiresOldNonTerminalHistoryByTtl() throws Exception {
        TrackingSseService sse = new TrackingSseService(new SimpleMeterRegistry(), 1, 30);
        UUID orderId = UUID.randomUUID();
        sse.broadcastLocal(TrackingEvent.create(orderId, UUID.randomUUID(), 28.61, 77.20, "PICKED_UP", 10));
        assertThat(sse.trackedHistoryOrderCount()).isEqualTo(1);

        Thread.sleep(1150);
        sse.cleanupExpiredHistory();
        assertThat(sse.trackedHistoryOrderCount()).isZero();
    }
}

package com.tomato.live;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.config.AppProperties;
import com.tomato.live.location.service.RiderLocationService;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.rider.entity.Rider;
import com.tomato.live.rider.entity.RiderStatus;
import com.tomato.live.rider.repository.RiderRepository;
import com.tomato.live.security.UserPrincipal;
import com.tomato.live.tracking.service.EtaService;
import com.tomato.live.tracking.service.TrackingEventBus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class RiderLocationOptimizationTest {

    @Test
    @DisplayName("High-frequency 5s pings cache rider metadata and query only active orders (never historical)")
    void cachesRiderMetaAndQueriesOnlyActiveOrders() {
        RiderRepository riderRepo = mock(RiderRepository.class);
        RiderLocationStore locStore = mock(RiderLocationStore.class);
        OrderRepository orderRepo = mock(OrderRepository.class);
        EtaService etaService = mock(EtaService.class);
        TrackingEventBus bus = mock(TrackingEventBus.class);

        UUID userId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        Rider rider = new Rider(riderId, userId, "BIKE", 2, RiderStatus.ONLINE);
        when(riderRepo.findById(riderId)).thenReturn(Optional.of(rider));
        when(orderRepo.findByAssignedRiderIdAndStatusInOrderByCreatedAtAsc(eq(riderId), any()))
                .thenReturn(List.of());

        RiderLocationService service = new RiderLocationService(riderRepo, locStore, orderRepo, etaService, bus);
        UserPrincipal principal = new UserPrincipal(userId, "r@t.test", Role.RIDER, riderId);

        for (int i = 0; i < 5; i++) {
            Map<String, Object> res = service.recordLocation(riderId, 28.6139 + i * 0.0001, 77.2090, principal);
            assertThat(res.get("storedInRedis")).isEqualTo(true);
        }

        // Rider DB row read ONCE across 5 consecutive GPS pings thanks to 30s cache
        verify(riderRepo, times(1)).findById(riderId);
        // Historical delivered query NEVER called
        verify(orderRepo, never()).findByAssignedRiderIdOrderByCreatedAtDesc(any());
        // Active-only query called with READY & PICKED_UP
        verify(orderRepo, times(5)).findByAssignedRiderIdAndStatusInOrderByCreatedAtAsc(
                eq(riderId), eq(List.of(OrderStatus.READY, OrderStatus.PICKED_UP)));
    }

    @Test
    @DisplayName("Redis failure during ping is handled gracefully without throwing 500")
    void handlesRedisFailureGracefully() {
        RiderRepository riderRepo = mock(RiderRepository.class);
        RiderLocationStore locStore = mock(RiderLocationStore.class);
        OrderRepository orderRepo = mock(OrderRepository.class);
        UUID userId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        when(riderRepo.findById(riderId)).thenReturn(Optional.of(new Rider(riderId, userId, "BIKE", 2, RiderStatus.ONLINE)));
        doThrow(new RuntimeException("redis down")).when(locStore).updateLocation(eq(riderId), anyDouble(), anyDouble(), any());
        when(orderRepo.findByAssignedRiderIdAndStatusInOrderByCreatedAtAsc(eq(riderId), any())).thenReturn(List.of());

        RiderLocationService service = new RiderLocationService(
                riderRepo, locStore, orderRepo, mock(EtaService.class), mock(TrackingEventBus.class));
        UserPrincipal principal = new UserPrincipal(userId, "r@t.test", Role.RIDER, riderId);

        Map<String, Object> res = service.recordLocation(riderId, 28.6139, 77.2090, principal);
        assertThat(res.get("storedInRedis")).isEqualTo(false);
    }
}

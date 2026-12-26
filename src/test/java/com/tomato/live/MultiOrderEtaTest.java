package com.tomato.live;

import com.tomato.live.config.AppProperties;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.entity.PaymentStatus;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.tracking.service.EtaService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MultiOrderEtaTest {

    private EtaService buildService(RestaurantRepository restRepo, OrderRepository orderRepo) {
        AppProperties.Dispatch props = new AppProperties.Dispatch(
                30, 60, 15.0, 100, "s", "d", "g", 5, 15, 60, 20, 24.0, true, true, 500, 2000, 10000);
        return new EtaService(mock(RiderLocationStore.class), restRepo, orderRepo, props);
    }

    @Test
    @DisplayName("Second order ETA includes travel time and handoff buffer for earlier assigned stop")
    void multiOrderEtaExceedsSingleOrderEta() {
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        OrderRepository orderRepo = mock(OrderRepository.class);
        UUID restId = UUID.randomUUID();
        Restaurant rest = new Restaurant(restId, UUID.randomUUID(), "K", "CP", 28.6139, 77.2090, "Indian");
        when(restRepo.findById(restId)).thenReturn(Optional.of(rest));

        Instant now = Instant.now();
        Order first = new Order(UUID.randomUUID(), UUID.randomUUID(), restId, new BigDecimal("200.00"),
                "North Stop", 28.6400, 77.2090, "k1", null);
        first.setPaymentStatus(PaymentStatus.SUCCEEDED);
        first.transitionTo(OrderStatus.ACCEPTED, now.minusSeconds(600));
        first.transitionTo(OrderStatus.READY, now.minusSeconds(400));
        first.transitionTo(OrderStatus.PICKED_UP, now.minusSeconds(200));

        Order second = new Order(UUID.randomUUID(), UUID.randomUUID(), restId, new BigDecimal("250.00"),
                "South Stop", 28.5900, 77.2090, "k2", null);
        second.setPaymentStatus(PaymentStatus.SUCCEEDED);
        second.transitionTo(OrderStatus.ACCEPTED, now.minusSeconds(300));
        second.transitionTo(OrderStatus.READY, now.minusSeconds(100));

        EtaService etaService = buildService(restRepo, orderRepo);
        Integer singleEta = etaService.calculateEtaMinutes(second, 28.6140, 77.2090, List.of(second));
        Integer batchedEta = etaService.calculateEtaMinutes(second, 28.6140, 77.2090, List.of(first, second));

        assertThat(singleEta).isNotNull();
        assertThat(batchedEta).isNotNull();
        assertThat(batchedEta).isGreaterThan(singleEta);
    }

    @Test
    @DisplayName("Returns null ETA when coordinates are unavailable instead of fabricating values")
    void returnsNullWhenCoordinatesMissing() {
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        UUID restId = UUID.randomUUID();
        when(restRepo.findById(restId)).thenReturn(Optional.empty());

        Order noCoords = new Order(UUID.randomUUID(), UUID.randomUUID(), restId, new BigDecimal("100.00"),
                "Unknown", null, null, "k3", null);
        EtaService etaService = buildService(restRepo, mock(OrderRepository.class));

        assertThat(etaService.calculateEtaMinutes(noCoords, null, null, List.of(noCoords))).isNull();
    }
}

package com.tomato.live;

import com.tomato.live.config.AppProperties;
import com.tomato.live.dispatch.service.BatchingCompatibilityService;
import com.tomato.live.order.entity.Order;
import com.tomato.live.restaurant.entity.Restaurant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class BatchingAndSurgeDispatchTest {

    private BatchingCompatibilityService buildService() {
        AppProperties.Dispatch props = new AppProperties.Dispatch(
                30, 60, 15.0, 100, "s", "d", "g", 5, 15, 60, 20, 24.0, true, true, 500, 2000, 10000);
        return new BatchingCompatibilityService(props);
    }

    @Test
    @DisplayName("Compatible nearby pickups and aligned drop-offs with <= 8 min added delay are batchable")
    void compatibleTwoOrderBatchAllowed() {
        BatchingCompatibilityService svc = buildService();
        Restaurant r1 = new Restaurant(UUID.randomUUID(), UUID.randomUUID(), "K1", "CP", 28.6139, 77.2090, "Ind");
        Restaurant r2 = new Restaurant(UUID.randomUUID(), UUID.randomUUID(), "K2", "CP", 28.6150, 77.2100, "Ind");
        Order o1 = new Order(UUID.randomUUID(), UUID.randomUUID(), r1.getId(), new BigDecimal("250.00"), "North 1", 28.6300, 77.2100, "b1", null);
        Order o2 = new Order(UUID.randomUUID(), UUID.randomUUID(), r2.getId(), new BigDecimal("250.00"), "North 2", 28.6350, 77.2110, "b2", null);

        var decision = svc.evaluate(o1, r1, o2, r2);
        assertThat(decision.compatible()).isTrue();
        assertThat(decision.addedDelayMinutes()).isLessThanOrEqualTo(BatchingCompatibilityService.MAX_ADDED_DELAY_MINUTES);
    }

    @Test
    @DisplayName("Diverging opposite-direction drop-offs are rejected from batching")
    void incompatibleDirectionRejected() {
        BatchingCompatibilityService svc = buildService();
        Restaurant r1 = new Restaurant(UUID.randomUUID(), UUID.randomUUID(), "K1", "CP", 28.6139, 77.2090, "Ind");
        Order o1 = new Order(UUID.randomUUID(), UUID.randomUUID(), r1.getId(), new BigDecimal("250.00"), "Far North", 28.6600, 77.2090, "b3", null);
        Order o2 = new Order(UUID.randomUUID(), UUID.randomUUID(), r1.getId(), new BigDecimal("250.00"), "Far South", 28.5600, 77.2090, "b4", null);

        var decision = svc.evaluate(o1, r1, o2, r1);
        assertThat(decision.compatible()).isFalse();
        assertThat(decision.reason()).contains("diverge");
    }

    @Test
    @DisplayName("Far pickups or missing coordinates reject batching safely")
    void farPickupsAndMissingCoordsRejected() {
        BatchingCompatibilityService svc = buildService();
        Restaurant r1 = new Restaurant(UUID.randomUUID(), UUID.randomUUID(), "K1", "CP", 28.6139, 77.2090, "Ind");
        Restaurant rFar = new Restaurant(UUID.randomUUID(), UUID.randomUUID(), "KFar", "Noida", 28.6600, 77.2500, "Ind");
        Order o1 = new Order(UUID.randomUUID(), UUID.randomUUID(), r1.getId(), new BigDecimal("250.00"), "A", 28.6200, 77.2100, "b5", null);
        Order o2 = new Order(UUID.randomUUID(), UUID.randomUUID(), rFar.getId(), new BigDecimal("250.00"), "B", 28.6210, 77.2110, "b6", null);

        assertThat(svc.evaluate(o1, r1, o2, rFar).compatible()).isFalse();

        Order noCoords = new Order(UUID.randomUUID(), UUID.randomUUID(), r1.getId(), new BigDecimal("250.00"), "C", null, null, "b7", null);
        assertThat(svc.evaluate(o1, r1, noCoords, r1).compatible()).isFalse();
    }

    @Test
    @DisplayName("Surge widens search radius dynamically up to safe 25 km cap")
    void surgeWidensSearchRadiusWithCap() {
        BatchingCompatibilityService svc = buildService();
        assertThat(svc.computeEffectiveSearchRadiusKm(1.0)).isEqualTo(15.0);
        assertThat(svc.computeEffectiveSearchRadiusKm(1.5)).isEqualTo(22.5);
        assertThat(svc.computeEffectiveSearchRadiusKm(4.0)).isEqualTo(25.0); // bounded!
    }
}

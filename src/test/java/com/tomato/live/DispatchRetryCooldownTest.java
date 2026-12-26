package com.tomato.live;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.dispatch.entity.DeliveryOffer;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DeliveryOfferRepository;
import com.tomato.live.dispatch.repository.DispatchEventRepository;
import com.tomato.live.dispatch.service.DispatchService;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.entity.PaymentStatus;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.rider.entity.Rider;
import com.tomato.live.rider.entity.RiderStatus;
import com.tomato.live.rider.repository.RiderRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "app.dispatch.expired-rider-cooldown-seconds=60",
        "app.dispatch.max-dispatch-attempts-per-order=3"
})
@ActiveProfiles("test")
@Import(TestRedisAdapters.class)
class DispatchRetryCooldownTest {

    @Autowired private UserRepository userRepository;
    @Autowired private CustomerRepository customerRepository;
    @Autowired private RestaurantRepository restaurantRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private DeliveryOfferRepository offerRepository;
    @Autowired private DispatchEventRepository dispatchEventRepository;
    @Autowired private RiderLocationStore locationStore;
    @Autowired private DispatchService dispatchService;

    private record Fixture(Order order, Rider nearRider, Rider farRider) {}

    private static final java.util.concurrent.atomic.AtomicInteger TEST_SLOT = new java.util.concurrent.atomic.AtomicInteger(0);

    private Fixture createFixture(boolean includeFarRider) {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        // Isolate each test geographically by 0.5 deg (~55km) so shared in-memory GEO never cross-contaminates.
        double baseLat = 28.6139 + TEST_SLOT.getAndIncrement() * 0.5;
        double baseLng = 77.2090;
        User cu = userRepository.save(new User(UUID.randomUUID(), "cd-c-" + sfx + "@t.test", "hash", "Cust", Role.CUSTOMER));
        Customer c = customerRepository.save(new Customer(UUID.randomUUID(), cu.getId(), "999", "CP", baseLat + 0.006, baseLng + 0.001));
        User ru = userRepository.save(new User(UUID.randomUUID(), "cd-r-" + sfx + "@t.test", "hash", "Rest", Role.RESTAURANT));
        Restaurant r = restaurantRepository.save(new Restaurant(UUID.randomUUID(), ru.getId(), "Kitchen " + sfx, "CP", baseLat, baseLng, "Indian"));

        User r1u = userRepository.save(new User(UUID.randomUUID(), "cd-ri1-" + sfx + "@t.test", "hash", "Near", Role.RIDER));
        Rider near = riderRepository.save(new Rider(UUID.randomUUID(), r1u.getId(), "BIKE", 2, RiderStatus.ONLINE));
        Instant now = Instant.now();
        near.setLastLocation(baseLat + 0.0001, baseLng + 0.0001, now);
        riderRepository.save(near);
        locationStore.updateLocation(near.getId(), baseLat + 0.0001, baseLng + 0.0001, now);

        Rider far = null;
        if (includeFarRider) {
            User r2u = userRepository.save(new User(UUID.randomUUID(), "cd-ri2-" + sfx + "@t.test", "hash", "Far", Role.RIDER));
            far = riderRepository.save(new Rider(UUID.randomUUID(), r2u.getId(), "BIKE", 2, RiderStatus.ONLINE));
            far.setLastLocation(baseLat + 0.016, baseLng + 0.011, now);
            riderRepository.save(far);
            locationStore.updateLocation(far.getId(), baseLat + 0.016, baseLng + 0.011, now);
        }

        Order order = new Order(UUID.randomUUID(), c.getId(), r.getId(), new BigDecimal("250.00"),
                "CP", baseLat + 0.006, baseLng + 0.001, "cd-idem-" + sfx, null);
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        order.transitionTo(OrderStatus.ACCEPTED, now);
        order.transitionTo(OrderStatus.READY, now);
        orderRepository.save(order);
        return new Fixture(order, near, far);
    }

    @Test
    @DisplayName("Prefers untried farther rider over cooldown-elapsed expired rider")
    void prefersUntriedRiderOverExpiredRider() {
        Fixture f = createFixture(true);

        // Seed an expired offer from 2 minutes ago (cooldown elapsed) for the NEAR rider
        DeliveryOffer oldExpired = new DeliveryOffer(UUID.randomUUID(), f.order().getId(), f.nearRider().getId(),
                0.02, 1.0, Instant.now().minusSeconds(180), Instant.now().minusSeconds(150));
        oldExpired.setStatus(OfferStatus.EXPIRED, Instant.now().minusSeconds(150));
        offerRepository.save(oldExpired);

        Optional<DeliveryOffer> next = dispatchService.dispatchOrder(f.order().getId());
        assertThat(next).isPresent();
        assertThat(next.get().getRiderId()).isEqualTo(f.farRider().getId());
    }

    @Test
    @DisplayName("Expired rider is skipped during cooldown and retried after cooldown elapses")
    void retriesExpiredRiderAfterCooldown() {
        Fixture f = createFixture(false);

        // 1. Freshly expired offer (5s ago) -> rider still in 60s cooldown -> EXHAUSTED
        DeliveryOffer recentExpired = new DeliveryOffer(UUID.randomUUID(), f.order().getId(), f.nearRider().getId(),
                0.02, 1.0, Instant.now().minusSeconds(35), Instant.now().minusSeconds(5));
        recentExpired.setStatus(OfferStatus.EXPIRED, Instant.now().minusSeconds(5));
        offerRepository.save(recentExpired);

        Optional<DeliveryOffer> duringCooldown = dispatchService.dispatchOrder(f.order().getId());
        assertThat(duringCooldown).isEmpty();
        assertThat(dispatchEventRepository.findTop50ByOrderIdOrderByCreatedAtDesc(f.order().getId()))
                .anyMatch(e -> "EXHAUSTED".equals(e.getStatus()) && e.getLastError() != null && e.getLastError().contains("cooldown"));

        // 2. Move expired offer back past cooldown (120s ago) -> order becomes dispatchable again!
        recentExpired.setStatus(OfferStatus.EXPIRED, Instant.now().minusSeconds(120));
        offerRepository.save(recentExpired);

        Optional<DeliveryOffer> afterCooldown = dispatchService.dispatchOrder(f.order().getId());
        assertThat(afterCooldown).isPresent();
        assertThat(afterCooldown.get().getRiderId()).isEqualTo(f.nearRider().getId());
    }

    @Test
    @DisplayName("Stops retrying after max dispatch attempts to prevent endless loops")
    void enforcesMaxDispatchAttempts() {
        Fixture f = createFixture(false);
        for (int i = 0; i < 3; i++) {
            DeliveryOffer expired = new DeliveryOffer(UUID.randomUUID(), f.order().getId(), f.nearRider().getId(),
                    0.02, 1.0, Instant.now().minusSeconds(300 + i), Instant.now().minusSeconds(270 + i));
            expired.setStatus(OfferStatus.EXPIRED, Instant.now().minusSeconds(270 + i));
            offerRepository.save(expired);
        }

        Optional<DeliveryOffer> capped = dispatchService.dispatchOrder(f.order().getId());
        assertThat(capped).isEmpty();
        assertThat(dispatchEventRepository.findTop50ByOrderIdOrderByCreatedAtDesc(f.order().getId()))
                .anyMatch(e -> "EXHAUSTED".equals(e.getStatus()) && e.getLastError() != null && e.getLastError().contains("Max dispatch attempts"));
    }
}

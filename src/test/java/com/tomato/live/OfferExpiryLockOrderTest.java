package com.tomato.live;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.common.exception.ApiException;
import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.dispatch.entity.DeliveryOffer;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DeliveryAssignmentRepository;
import com.tomato.live.dispatch.repository.DeliveryOfferRepository;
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
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestRedisAdapters.class)
class OfferExpiryLockOrderTest {

    private static final AtomicInteger SLOT = new AtomicInteger(10);

    @Autowired private UserRepository userRepository;
    @Autowired private CustomerRepository customerRepository;
    @Autowired private RestaurantRepository restaurantRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private DeliveryOfferRepository offerRepository;
    @Autowired private DeliveryAssignmentRepository assignmentRepository;
    @Autowired private RiderLocationStore locationStore;
    @Autowired private DispatchService dispatchService;

    private record RaceFixture(Order order, Rider r1, Rider r2, DeliveryOffer overdueOffer) {}

    private RaceFixture seedFixture() {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        double baseLat = 28.6139 + SLOT.getAndIncrement() * 0.5;
        double baseLng = 77.2090;
        User cu = userRepository.save(new User(UUID.randomUUID(), "ex-c-" + sfx + "@t.test", "hash", "Cust", Role.CUSTOMER));
        Customer c = customerRepository.save(new Customer(UUID.randomUUID(), cu.getId(), "999", "CP", baseLat + 0.006, baseLng + 0.001));
        User ru = userRepository.save(new User(UUID.randomUUID(), "ex-r-" + sfx + "@t.test", "hash", "Rest", Role.RESTAURANT));
        Restaurant r = restaurantRepository.save(new Restaurant(UUID.randomUUID(), ru.getId(), "K-" + sfx, "CP", baseLat, baseLng, "Indian"));

        Instant now = Instant.now();
        User u1 = userRepository.save(new User(UUID.randomUUID(), "ex-ri1-" + sfx + "@t.test", "hash", "R1", Role.RIDER));
        Rider r1 = riderRepository.save(new Rider(UUID.randomUUID(), u1.getId(), "BIKE", 2, RiderStatus.ONLINE));
        r1.setLastLocation(baseLat + 0.0001, baseLng + 0.0001, now);
        riderRepository.save(r1);
        locationStore.updateLocation(r1.getId(), baseLat + 0.0001, baseLng + 0.0001, now);

        User u2 = userRepository.save(new User(UUID.randomUUID(), "ex-ri2-" + sfx + "@t.test", "hash", "R2", Role.RIDER));
        Rider r2 = riderRepository.save(new Rider(UUID.randomUUID(), u2.getId(), "BIKE", 2, RiderStatus.ONLINE));
        r2.setLastLocation(baseLat + 0.005, baseLng + 0.005, now);
        riderRepository.save(r2);
        locationStore.updateLocation(r2.getId(), baseLat + 0.005, baseLng + 0.005, now);

        Order order = new Order(UUID.randomUUID(), c.getId(), r.getId(), new BigDecimal("250.00"),
                "CP", baseLat + 0.006, baseLng + 0.001, "ex-idem-" + sfx, null);
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        order.transitionTo(OrderStatus.ACCEPTED, now);
        order.transitionTo(OrderStatus.READY, now);
        orderRepository.save(order);

        DeliveryOffer overdue = offerRepository.save(new DeliveryOffer(
                UUID.randomUUID(), order.getId(), r1.getId(), 0.02, 1.0,
                now.minusSeconds(60), now.minusSeconds(5)
        ));
        return new RaceFixture(order, r1, r2, overdue);
    }

    @Test
    @DisplayName("Expired offer rejects late accept with 410 and re-dispatches to next rider in independent TX")
    void expiredOfferRejectedAndRedispatchedToNextRider() {
        RaceFixture f = seedFixture();
        int expired = dispatchService.expireOverdueOffers();
        assertThat(expired).isGreaterThanOrEqualTo(1);

        assertThat(offerRepository.findById(f.overdueOffer().getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.EXPIRED);

        assertThatThrownBy(() -> dispatchService.acceptOffer(f.r1().getId(), f.overdueOffer().getId()))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getStatus()).isEqualTo(HttpStatus.GONE));

        List<DeliveryOffer> pending = offerRepository.findByOrderId(f.order().getId()).stream()
                .filter(o -> o.getStatus() == OfferStatus.PENDING)
                .toList();
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0).getRiderId()).isEqualTo(f.r2().getId());
    }

    @Test
    @DisplayName("Concurrent expireOverdueOffers and acceptOffer never deadlock or assign an expired offer")
    void concurrentExpireAndAcceptAreDeadlockFree() throws Exception {
        RaceFixture f = seedFixture();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        Future<?> expireTask = pool.submit(() -> {
            ready.countDown();
            go.await();
            return dispatchService.expireOverdueOffers();
        });
        Future<?> acceptTask = pool.submit(() -> {
            ready.countDown();
            go.await();
            try {
                return dispatchService.acceptOffer(f.r1().getId(), f.overdueOffer().getId());
            } catch (ApiException ex) {
                return ex.getStatus();
            }
        });
        ready.await();
        go.countDown();

        expireTask.get();
        Object acceptResult = acceptTask.get();
        pool.shutdown();

        assertThat(acceptResult).isEqualTo(HttpStatus.GONE);
        assertThat(assignmentRepository.existsByOrderId(f.order().getId())).isFalse();
        assertThat(offerRepository.findById(f.overdueOffer().getId()).orElseThrow().getStatus())
                .isEqualTo(OfferStatus.EXPIRED);
    }
}

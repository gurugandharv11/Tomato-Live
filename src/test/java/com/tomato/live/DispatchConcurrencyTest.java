package com.tomato.live;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.dispatch.entity.DeliveryAssignment;
import com.tomato.live.dispatch.entity.DeliveryOffer;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DeliveryAssignmentRepository;
import com.tomato.live.dispatch.repository.DeliveryOfferRepository;
import com.tomato.live.dispatch.service.DispatchService;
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
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestRedisAdapters.class)
class DispatchConcurrencyTest {

    @Autowired private UserRepository userRepository;
    @Autowired private CustomerRepository customerRepository;
    @Autowired private RestaurantRepository restaurantRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private DeliveryOfferRepository offerRepository;
    @Autowired private DeliveryAssignmentRepository assignmentRepository;
    @Autowired private DispatchService dispatchService;
    @Autowired private TestRedisAdapters.InMemoryRiderLocationStore locationStore;

    @Test
    @DisplayName("100 concurrent accept attempts on the SAME order yield EXACTLY 1 assignment")
    void hundredConcurrentAcceptsYieldSingleAssignment() throws Exception {
        Fixture f = createFixture(1, 2);
        Order order = createReadyOrder(f.customerId, f.restaurantId);
        DeliveryOffer offer = new DeliveryOffer(
                UUID.randomUUID(), order.getId(), f.riderIds.get(0),
                0.5, 1.0, Instant.now(), Instant.now().plusSeconds(30));
        offerRepository.saveAndFlush(offer);

        int threads = 100;
        ExecutorService pool = Executors.newFixedThreadPool(24);
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger rejections = new AtomicInteger();

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                try {
                    startGate.await();
                    dispatchService.acceptOffer(f.riderIds.get(0), offer.getId());
                    successes.incrementAndGet();
                } catch (Exception ex) {
                    rejections.incrementAndGet();
                }
            }));
        }
        startGate.countDown();
        for (Future<?> future : futures) future.get(20, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(successes.get()).isEqualTo(1);
        assertThat(rejections.get()).isEqualTo(99);
        assertThat(assignmentRepository.findByOrderId(order.getId())).isPresent();
        Rider updatedRider = riderRepository.findById(f.riderIds.get(0)).orElseThrow();
        assertThat(updatedRider.getActiveOrders()).isEqualTo(1);
    }

    @Test
    @DisplayName("50 concurrent workers dispatching the SAME order create at most 1 pending offer")
    void parallelWorkersCreateSinglePendingOffer() throws Exception {
        Fixture f = createFixture(5, 2);
        Order order = createReadyOrder(f.customerId, f.restaurantId);

        int threads = 50;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                try {
                    startGate.await();
                    dispatchService.dispatchOrder(order.getId());
                } catch (Exception ignored) {
                }
            }));
        }
        startGate.countDown();
        for (Future<?> future : futures) future.get(20, TimeUnit.SECONDS);
        pool.shutdown();

        long pendingCount = offerRepository.findByOrderId(order.getId()).stream()
                .filter(o -> o.getStatus() == OfferStatus.PENDING)
                .count();
        assertThat(pendingCount).isEqualTo(1);
    }

    @Test
    @DisplayName("Rider capacity (capacity=2) is NEVER exceeded under concurrent offer acceptance")
    void riderCapacityNeverExceeded() throws Exception {
        Fixture f = createFixture(1, 2);
        UUID riderId = f.riderIds.get(0);
        int offerCount = 20;
        List<DeliveryOffer> offers = new ArrayList<>();
        for (int i = 0; i < offerCount; i++) {
            Order order = createReadyOrder(f.customerId, f.restaurantId);
            DeliveryOffer offer = new DeliveryOffer(
                    UUID.randomUUID(), order.getId(), riderId,
                    0.4, 1.0, Instant.now(), Instant.now().plusSeconds(30));
            offers.add(offerRepository.saveAndFlush(offer));
        }

        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();

        List<Future<?>> futures = new ArrayList<>();
        for (DeliveryOffer offer : offers) {
            futures.add(pool.submit(() -> {
                try {
                    startGate.await();
                    dispatchService.acceptOffer(riderId, offer.getId());
                    successes.incrementAndGet();
                } catch (Exception ignored) {
                }
            }));
        }
        startGate.countDown();
        for (Future<?> future : futures) future.get(20, TimeUnit.SECONDS);
        pool.shutdown();

        Rider rider = riderRepository.findById(riderId).orElseThrow();
        assertThat(successes.get()).isEqualTo(2);
        assertThat(rider.getActiveOrders()).isEqualTo(2);
        assertThat(rider.getActiveOrders()).isLessThanOrEqualTo(rider.getCapacity());
        assertThat(assignmentRepository.findByRiderIdAndStatus(riderId, "ACTIVE")).hasSize(2);
    }

    @Test
    @DisplayName("Stress: 100 riders x 300 orders dispatched concurrently — ZERO duplicate assignments, ZERO capacity violations")
    void stressHundredRidersThreeHundredOrders() throws Exception {
        Fixture f = createFixture(100, 2); // total capacity = 200 active orders
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            orders.add(createReadyOrder(f.customerId, f.restaurantId));
        }

        ExecutorService pool = Executors.newFixedThreadPool(16);
        List<Future<?>> futures = new ArrayList<>();
        for (Order order : orders) {
            futures.add(pool.submit(() -> {
                try {
                    Optional<DeliveryOffer> offerOpt = dispatchService.dispatchOrder(order.getId());
                    if (offerOpt.isPresent()) {
                        DeliveryOffer offer = offerOpt.get();
                        dispatchService.acceptOffer(offer.getRiderId(), offer.getId());
                    }
                } catch (Exception ignored) {
                }
            }));
        }
        for (Future<?> future : futures) future.get(30, TimeUnit.SECONDS);
        pool.shutdown();

        List<DeliveryAssignment> allAssignments = assignmentRepository.findAll();
        Set<UUID> uniqueOrderIds = allAssignments.stream()
                .map(DeliveryAssignment::getOrderId)
                .collect(Collectors.toSet());
        // ZERO duplicate assignments
        assertThat(uniqueOrderIds).hasSize(allAssignments.size());

        // ZERO capacity violations across all 100 riders
        for (UUID riderId : f.riderIds) {
            Rider r = riderRepository.findById(riderId).orElseThrow();
            long active = assignmentRepository.findByRiderIdAndStatus(riderId, "ACTIVE").size();
            assertThat(active).isLessThanOrEqualTo(r.getCapacity());
            assertThat(r.getActiveOrders()).isLessThanOrEqualTo(r.getCapacity());
            assertThat(r.getActiveOrders()).isEqualTo(active);
        }
    }

    private Fixture createFixture(int numRiders, int capacity) {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        UUID custUserId = UUID.randomUUID();
        userRepository.save(new User(custUserId, "c-" + tag + "@tomato.live", "hash", "Test Cust", Role.CUSTOMER));
        Customer cust = customerRepository.save(new Customer(UUID.randomUUID(), custUserId, "999", "Addr", 28.615, 77.211));

        UUID restUserId = UUID.randomUUID();
        userRepository.save(new User(restUserId, "r-" + tag + "@tomato.live", "hash", "Test Rest", Role.RESTAURANT));
        Restaurant rest = restaurantRepository.save(new Restaurant(UUID.randomUUID(), restUserId, "Rest " + tag, "Addr", 28.6139, 77.2090, "Indian"));

        List<UUID> riderIds = new ArrayList<>();
        Instant now = Instant.now();
        for (int i = 0; i < numRiders; i++) {
            UUID uId = UUID.randomUUID();
            userRepository.save(new User(uId, "ri-" + tag + "-" + i + "@tomato.live", "hash", "Rider " + i, Role.RIDER));
            Rider r = new Rider(UUID.randomUUID(), uId, "BIKE", capacity, RiderStatus.ONLINE);
            double lat = 28.6139 + (i % 10) * 0.001;
            double lng = 77.2090 + (i / 10) * 0.001;
            r.setLastLocation(lat, lng, now);
            riderRepository.save(r);
            locationStore.updateLocation(r.getId(), lat, lng, now);
            riderIds.add(r.getId());
        }
        return new Fixture(cust.getId(), rest.getId(), riderIds);
    }

    private Order createReadyOrder(UUID customerId, UUID restaurantId) {
        Order order = new Order(UUID.randomUUID(), customerId, restaurantId,
                new BigDecimal("250.00"), "Test Drop", 28.620, 77.215,
                "idem-" + UUID.randomUUID(), null);
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        order.transitionTo(OrderStatus.ACCEPTED, Instant.now());
        order.transitionTo(OrderStatus.READY, Instant.now());
        return orderRepository.saveAndFlush(order);
    }

    private record Fixture(UUID customerId, UUID restaurantId, List<UUID> riderIds) {}
}

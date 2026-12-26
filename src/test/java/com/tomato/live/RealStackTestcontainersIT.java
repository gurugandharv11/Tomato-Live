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
import com.tomato.live.location.service.NearbyRider;
import com.tomato.live.location.service.RiderGeoPoint;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.entity.PaymentStatus;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.payment.service.PaymentWebhookService;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.rider.entity.Rider;
import com.tomato.live.rider.entity.RiderStatus;
import com.tomato.live.rider.repository.RiderRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Full real-infrastructure concurrency & Lua correctness verification using
 * REAL PostgreSQL 16 and REAL Redis 7 via Testcontainers.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
class RealStackTestcontainersIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("tomato_live")
            .withUsername("postgres")
            .withPassword("testpass");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("app.redis.enabled", () -> "true");
        registry.add("app.dispatch.enable-worker", () -> "false");
        registry.add("app.dispatch.enable-scheduler", () -> "false");
        registry.add("app.eval.mode", () -> "true");
        registry.add("app.payment.webhook-secret", () -> "whsec_aiopen_r2_test");
    }

    @Autowired private RiderLocationStore locationStore;
    @Autowired private PaymentWebhookService webhookService;
    @Autowired private DispatchService dispatchService;
    @Autowired private OrderRepository orderRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private RestaurantRepository restaurantRepository;
    @Autowired private CustomerRepository customerRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private DeliveryOfferRepository offerRepository;
    @Autowired private DeliveryAssignmentRepository assignmentRepository;

    private static final AtomicInteger SLOT = new AtomicInteger(0);

    private Order createReadyOrder(double lat, double lng) {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        User cu = userRepository.save(new User(UUID.randomUUID(), "rs-c-" + sfx + "@t.test", "h", "C", Role.CUSTOMER));
        Customer c = customerRepository.save(new Customer(UUID.randomUUID(), cu.getId(), "9", "CP", lat + 0.005, lng + 0.005));
        User ru = userRepository.save(new User(UUID.randomUUID(), "rs-r-" + sfx + "@t.test", "h", "R", Role.RESTAURANT));
        Restaurant r = restaurantRepository.save(new Restaurant(UUID.randomUUID(), ru.getId(), "K-" + sfx, "CP", lat, lng, "Ind"));
        Instant now = Instant.now();
        Order o = new Order(UUID.randomUUID(), c.getId(), r.getId(), new BigDecimal("500.00"), "CP", lat + 0.005, lng + 0.005, "rs-" + sfx, null);
        o.setPaymentStatus(PaymentStatus.SUCCEEDED);
        o.transitionTo(OrderStatus.ACCEPTED, now);
        o.transitionTo(OrderStatus.READY, now);
        return orderRepository.save(o);
    }

    private Rider createOnlineRider(int capacity, double lat, double lng) {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        User u = userRepository.save(new User(UUID.randomUUID(), "rs-ri-" + sfx + "@t.test", "h", "Ri", Role.RIDER));
        Rider ri = riderRepository.save(new Rider(UUID.randomUUID(), u.getId(), "BIKE", capacity, RiderStatus.ONLINE));
        Instant now = Instant.now();
        ri.setLastLocation(lat, lng, now);
        riderRepository.save(ri);
        locationStore.updateLocation(ri.getId(), lat, lng, now);
        return ri;
    }

    @Test
    @DisplayName("Real Redis 7 Lua: atomic out-of-order GPS drop & atomic stale-rider eviction")
    void realRedisLuaOutOfOrderAndAtomicEviction() {
        UUID freshRider = UUID.randomUUID();
        UUID staleRider = UUID.randomUUID();
        Instant now = Instant.now();

        // Newer ping followed by older out-of-order ping
        locationStore.updateLocation(freshRider, 28.6200, 77.2200, now);
        locationStore.updateLocation(freshRider, 28.5000, 77.1000, now.minusSeconds(20));

        RiderGeoPoint stored = locationStore.getLocation(freshRider).orElseThrow();
        assertThat(stored.lat()).isCloseTo(28.6200, org.assertj.core.data.Offset.offset(0.0001));
        assertThat(stored.lng()).isCloseTo(77.2200, org.assertj.core.data.Offset.offset(0.0001));

        // Stale rider (90s old) evicted atomically; fresh rider preserved
        locationStore.updateLocation(staleRider, 28.6210, 77.2210, now.minusSeconds(90));
        List<UUID> evicted = locationStore.findAndEvictStaleRiders(Duration.ofSeconds(60), now);
        assertThat(evicted).contains(staleRider).doesNotContain(freshRider);
        assertThat(locationStore.getLocation(staleRider)).isEmpty();
        assertThat(locationStore.getLocation(freshRider)).isPresent();

        List<NearbyRider> nearby = locationStore.findNearby(28.6200, 77.2200, 5.0, 20);
        assertThat(nearby).extracting(NearbyRider::riderId).contains(freshRider).doesNotContain(staleRider);
    }

    @Test
    @DisplayName("Real PostgreSQL 16: simultaneous identical webhooks yield 1x 200 and 1x 409 (zero 500s); forged sig returns 401")
    void parallelIdenticalPaymentWebhooksOnPostgres() throws Exception {
        Order order = createReadyOrder(28.6139, 77.2090);
        // Reset payment status to PLACED/PENDING style test order
        long ts = Instant.now().getEpochSecond();
        String eventId = "evt_parallel_" + UUID.randomUUID().toString().substring(0, 8);
        String raw = "{\"id\":\"" + eventId + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""
                + order.getId() + "\",\"amount\":500.00}}";
        String sig = "t=" + ts + ",v1=" + webhookService.computeSignature(ts, raw);

        // Forged signature rejected with 401
        assertThatThrownBy(() -> webhookService.processWebhook(raw, "t=" + ts + ",v1=deadbeef"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));

        int threads = 2;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger okCount = new AtomicInteger();
        AtomicInteger replayCount = new AtomicInteger();
        List<Throwable> unexpected = Collections.synchronizedList(new ArrayList<>());

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                try { go.await(); } catch (InterruptedException ignored) {}
                try {
                    webhookService.processWebhook(raw, sig);
                    okCount.incrementAndGet();
                } catch (ApiException ex) {
                    if (ex.getStatus() == HttpStatus.CONFLICT && "WEBHOOK_REPLAY".equals(ex.getErrorCode())) {
                        replayCount.incrementAndGet();
                    } else {
                        unexpected.add(ex);
                    }
                } catch (Throwable t) {
                    unexpected.add(t);
                }
            }));
        }
        ready.await();
        go.countDown();
        for (Future<?> f : futures) f.get();
        pool.shutdown();

        assertThat(unexpected).isEmpty();
        assertThat(okCount.get()).isEqualTo(1);
        assertThat(replayCount.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("Real PostgreSQL 16 + Redis 7: 100 simultaneous accepts -> 1 winner; 50 parallel dispatch workers -> 1 pending offer")
    void hundredAcceptsAndFiftyWorkersOnRealStack() throws Exception {
        double baseLat = 29.5 + SLOT.getAndIncrement() * 0.5;
        Order order = createReadyOrder(baseLat, 77.2090);
        Rider rider = createOnlineRider(2, baseLat + 0.0001, 77.2091);

        // 50 parallel dispatch workers -> exactly 1 pending offer
        int workers = 50;
        CountDownLatch wReady = new CountDownLatch(workers);
        CountDownLatch wGo = new CountDownLatch(1);
        ExecutorService wPool = Executors.newFixedThreadPool(workers);
        List<Future<?>> wFutures = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            wFutures.add(wPool.submit(() -> {
                wReady.countDown();
                wGo.await();
                return dispatchService.dispatchOrder(order.getId());
            }));
        }
        wReady.await();
        wGo.countDown();
        for (Future<?> f : wFutures) f.get();
        wPool.shutdown();

        List<DeliveryOffer> pending = offerRepository.findByOrderId(order.getId()).stream()
                .filter(o -> o.getStatus() == OfferStatus.PENDING).toList();
        assertThat(pending).hasSize(1);
        UUID offerId = pending.get(0).getId();

        // 100 simultaneous accept attempts -> exactly 1 assignment
        int accepts = 100;
        CountDownLatch aReady = new CountDownLatch(accepts);
        CountDownLatch aGo = new CountDownLatch(1);
        ExecutorService aPool = Executors.newFixedThreadPool(accepts);
        AtomicInteger winners = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        List<Future<?>> aFutures = new ArrayList<>();
        for (int i = 0; i < accepts; i++) {
            aFutures.add(aPool.submit(() -> {
                aReady.countDown();
                try { aGo.await(); } catch (InterruptedException ignored) {}
                try {
                    dispatchService.acceptOffer(rider.getId(), offerId);
                    winners.incrementAndGet();
                } catch (ApiException ex) {
                    rejected.incrementAndGet();
                }
            }));
        }
        aReady.await();
        aGo.countDown();
        for (Future<?> f : aFutures) f.get();
        aPool.shutdown();

        assertThat(winners.get()).isEqualTo(1);
        assertThat(rejected.get()).isEqualTo(99);
        assertThat(assignmentRepository.existsByOrderId(order.getId())).isTrue();
    }

    @Test
    @DisplayName("Real PostgreSQL 16 + Redis 7: rider capacity-1 and capacity-2 races never exceed capacity")
    void capacityOneAndTwoRacesOnRealStack() throws Exception {
        for (int capacity : new int[]{1, 2}) {
            double baseLat = 31.0 + SLOT.getAndIncrement() * 0.5;
            Rider rider = createOnlineRider(capacity, baseLat, 77.2090);
            int totalOrders = 10;
            List<DeliveryOffer> offers = new ArrayList<>();
            Instant now = Instant.now();
            for (int i = 0; i < totalOrders; i++) {
                Order o = createReadyOrder(baseLat, 77.2090);
                offers.add(offerRepository.save(new DeliveryOffer(
                        UUID.randomUUID(), o.getId(), rider.getId(), 0.1, 1.0, now, now.plusSeconds(30))));
            }

            CountDownLatch ready = new CountDownLatch(totalOrders);
            CountDownLatch go = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(totalOrders);
            AtomicInteger accepted = new AtomicInteger();
            List<Future<?>> futures = new ArrayList<>();
            for (DeliveryOffer offer : offers) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try { go.await(); } catch (InterruptedException ignored) {}
                    try {
                        dispatchService.acceptOffer(rider.getId(), offer.getId());
                        accepted.incrementAndGet();
                    } catch (ApiException ignored) {}
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) f.get();
            pool.shutdown();

            Rider refreshed = riderRepository.findById(rider.getId()).orElseThrow();
            assertThat(accepted.get()).isEqualTo(capacity);
            assertThat(refreshed.getActiveOrders()).isEqualTo(capacity);
        }
    }
}

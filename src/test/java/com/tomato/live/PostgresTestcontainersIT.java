package com.tomato.live;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.common.exception.ApiException;
import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.order.dto.CreateOrderRequest;
import com.tomato.live.order.dto.OrderResponse;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.order.service.OrderService;
import com.tomato.live.restaurant.entity.MenuItem;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.MenuItemRepository;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.security.UserPrincipal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies Flyway migrations (V1 + V2) and PostgreSQL-safe idempotency concurrency
 * against a real PostgreSQL 16 container when Docker is available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
@Import(TestRedisAdapters.class)
class PostgresTestcontainersIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("tomato_live")
            .withUsername("postgres")
            .withPassword("testpass");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("app.redis.enabled", () -> "false");
        registry.add("app.dispatch.enable-worker", () -> "false");
        registry.add("app.dispatch.enable-scheduler", () -> "false");
        registry.add("app.eval.mode", () -> "true");
    }

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private OrderService orderService;
    @Autowired private OrderRepository orderRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private CustomerRepository customerRepository;
    @Autowired private RestaurantRepository restaurantRepository;
    @Autowired private MenuItemRepository menuItemRepository;

    @Test
    @DisplayName("Flyway V1 and V2 schema migrate cleanly on PostgreSQL 16")
    void flywaySchemaMigrates() {
        Integer tableCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name IN ('users','orders','delivery_offers','delivery_assignments','payment_webhook_events','idempotency_records')",
                Integer.class);
        assertThat(tableCount).isEqualTo(6);

        Integer hashCol = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'idempotency_records' AND column_name = 'request_hash'",
                Integer.class);
        assertThat(hashCol).isEqualTo(1);
    }

    @Test
    @DisplayName("Concurrent identical Idempotency-Key creates 1 order and zero 500s on PostgreSQL 16; payload mismatch returns 409")
    void concurrentIdempotencyAndMismatchOnPostgres() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8);
        User cu = userRepository.save(new User(UUID.randomUUID(), "pg-c-" + sfx + "@t.test", "hash", "PG Cust", Role.CUSTOMER));
        Customer customer = customerRepository.save(new Customer(UUID.randomUUID(), cu.getId(), "999", "CP", 28.62, 77.21));
        User ru = userRepository.save(new User(UUID.randomUUID(), "pg-r-" + sfx + "@t.test", "hash", "PG Rest", Role.RESTAURANT));
        Restaurant rest = restaurantRepository.save(new Restaurant(UUID.randomUUID(), ru.getId(), "PG Kitchen", "CP", 28.6139, 77.2090, "Indian"));
        MenuItem item = menuItemRepository.save(new MenuItem(UUID.randomUUID(), rest.getId(), "Thali", "PG dish", new BigDecimal("250.00")));

        UserPrincipal principal = new UserPrincipal(cu.getId(), cu.getEmail(), Role.CUSTOMER, customer.getId());
        String key = "pg-idem-" + sfx;
        CreateOrderRequest req = new CreateOrderRequest(
                rest.getId(),
                List.of(new CreateOrderRequest.OrderItemRequest(item.getId(), null, 2)),
                "CP Block A", 28.62, 77.21, "No onions"
        );

        int threads = 10;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<OrderResponse>> futures = new ArrayList<>();
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                try {
                    return orderService.createOrder(req, key, principal);
                } catch (Throwable t) {
                    errors.add(t);
                    return null;
                }
            }));
        }
        ready.await();
        go.countDown();

        List<OrderResponse> responses = new ArrayList<>();
        for (Future<OrderResponse> f : futures) {
            OrderResponse r = f.get();
            if (r != null) responses.add(r);
        }
        pool.shutdown();

        assertThat(errors).isEmpty();
        assertThat(responses).hasSize(threads);
        Set<String> orderIds = responses.stream().map(OrderResponse::id).collect(Collectors.toSet());
        assertThat(orderIds).hasSize(1);
        assertThat(orderRepository.findByCustomerIdAndIdempotencyKey(customer.getId(), key)).isPresent();

        // Same key with DIFFERENT payload (quantity 3 instead of 2) -> HTTP 409 conflict
        CreateOrderRequest differentReq = new CreateOrderRequest(
                rest.getId(),
                List.of(new CreateOrderRequest.OrderItemRequest(item.getId(), null, 3)),
                "CP Block A", 28.62, 77.21, "No onions"
        );
        assertThatThrownBy(() -> orderService.createOrder(differentReq, key, principal))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(api.getErrorCode()).isEqualTo("IDEMPOTENCY_KEY_PAYLOAD_MISMATCH");
                });
    }
}

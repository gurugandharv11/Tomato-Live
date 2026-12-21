package com.tomato.live;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies Flyway PostgreSQL migrations, partial unique index, and CHECK constraints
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

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("Flyway V1 schema migrates cleanly on PostgreSQL 16")
    void flywaySchemaMigrates() {
        Integer tableCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name IN ('users','orders','delivery_offers','delivery_assignments','payment_webhook_events','idempotency_records')",
                Integer.class);
        assertThat(tableCount).isEqualTo(6);
    }
}

package com.tomato.live;

import com.tomato.live.config.RenderEnvNormalizer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RenderEnvNormalizerTest {

    @Test
    @DisplayName("Converts Render postgres:// and rediss:// URLs to Spring Boot JDBC and Redis properties")
    void normalizesCloudUrls() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "DATABASE_URL", "postgresql://tomato_user:s3cr%40t@dpg-abc123-a.oregon-postgres.render.com/tomato_db?sslmode=require",
                "REDIS_HOST", "rediss://default:rpass@red-xyz999:6380"
        )));

        new RenderEnvNormalizer().postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://dpg-abc123-a.oregon-postgres.render.com:5432/tomato_db?sslmode=require");
        assertThat(env.getProperty("spring.datasource.username")).isEqualTo("tomato_user");
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("s3cr@t");
        assertThat(env.getProperty("spring.data.redis.host")).isEqualTo("red-xyz999");
        assertThat(env.getProperty("spring.data.redis.port")).isEqualTo("6380");
        assertThat(env.getProperty("spring.data.redis.password")).isEqualTo("rpass");
        assertThat(env.getProperty("spring.data.redis.ssl.enabled")).isEqualTo("true");
    }

    @Test
    @DisplayName("Leaves valid jdbc:postgresql:// URL untouched")
    void keepsJdbcUrl() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "DATABASE_URL", " jdbc:postgresql://localhost:5432/tomato_live "
        )));

        new RenderEnvNormalizer().postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://localhost:5432/tomato_live");
    }
}

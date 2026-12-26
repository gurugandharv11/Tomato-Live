package com.tomato.live.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Normalizes cloud-provider database/Redis URLs (e.g. Render, Neon, Upstash)
 * before Spring Boot initializes HikariCP, Flyway, or Lettuce.
 *
 * Supports:
 * - DATABASE_URL starting with postgres:// or postgresql:// -> jdbc:postgresql://host:port/db
 *   (and extracts username/password when not separately provided)
 * - REDIS_URL or REDIS_HOST starting with redis:// or rediss:// -> host, port, password, SSL
 */
public class RenderEnvNormalizer implements EnvironmentPostProcessor, Ordered {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication application) {
        Map<String, Object> overrides = new LinkedHashMap<>();

        normalizeDatabase(env, overrides);
        normalizeRedis(env, overrides);

        if (!overrides.isEmpty()) {
            env.getPropertySources().addFirst(new MapPropertySource("tomatoRenderEnvNormalizer", overrides));
        }
    }

    private void normalizeDatabase(ConfigurableEnvironment env, Map<String, Object> overrides) {
        String raw = trimValue(env.getProperty("DATABASE_URL"));
        if (raw == null) {
            raw = trimValue(env.getProperty("spring.datasource.url"));
        }
        if (raw == null) return;

        if (raw.startsWith("jdbc:")) {
            // Ensure trimmed value is used if user accidentally pasted spaces
            overrides.put("spring.datasource.url", raw);
            return;
        }

        if (raw.startsWith("postgres://") || raw.startsWith("postgresql://")) {
            try {
                URI uri = URI.create(raw);
                String host = uri.getHost();
                if (host == null || host.isBlank()) return;
                int port = uri.getPort() > 0 ? uri.getPort() : 5432;
                String path = (uri.getPath() == null || uri.getPath().isBlank()) ? "/postgres" : uri.getPath();
                String query = uri.getQuery() != null && !uri.getQuery().isBlank() ? "?" + uri.getQuery() : "";

                overrides.put("spring.datasource.url", "jdbc:postgresql://" + host + ":" + port + path + query);

                String userInfo = uri.getRawUserInfo();
                if (userInfo != null && !userInfo.isBlank()) {
                    int sep = userInfo.indexOf(':');
                    String user = sep >= 0 ? userInfo.substring(0, sep) : userInfo;
                    String pass = sep >= 0 ? userInfo.substring(sep + 1) : "";
                    if (isBlank(env.getProperty("DATABASE_USERNAME")) && !user.isBlank()) {
                        overrides.put("spring.datasource.username", URLDecoder.decode(user, StandardCharsets.UTF_8));
                    }
                    if (isBlank(env.getProperty("DATABASE_PASSWORD")) && !pass.isEmpty()) {
                        overrides.put("spring.datasource.password", URLDecoder.decode(pass, StandardCharsets.UTF_8));
                    }
                }
            } catch (IllegalArgumentException ignored) {
                // Leave original property so Spring reports the exact invalid URL
            }
        }
    }

    private void normalizeRedis(ConfigurableEnvironment env, Map<String, Object> overrides) {
        String candidate = trimValue(env.getProperty("REDIS_URL"));
        if (candidate == null) {
            String hostProp = trimValue(env.getProperty("REDIS_HOST"));
            if (hostProp != null && (hostProp.startsWith("redis://") || hostProp.startsWith("rediss://"))) {
                candidate = hostProp;
            }
        }
        if (candidate == null) return;

        if (candidate.startsWith("redis://") || candidate.startsWith("rediss://")) {
            try {
                URI uri = URI.create(candidate);
                boolean ssl = candidate.startsWith("rediss://");
                if (uri.getHost() != null && !uri.getHost().isBlank()) {
                    overrides.put("spring.data.redis.host", uri.getHost());
                }
                if (uri.getPort() > 0) {
                    overrides.put("spring.data.redis.port", uri.getPort());
                }
                overrides.put("spring.data.redis.ssl.enabled", ssl);

                String userInfo = uri.getRawUserInfo();
                if (userInfo != null && !userInfo.isBlank()) {
                    int sep = userInfo.indexOf(':');
                    String pass = sep >= 0 ? userInfo.substring(sep + 1) : userInfo;
                    if (isBlank(env.getProperty("REDIS_PASSWORD")) && !pass.isEmpty()) {
                        overrides.put("spring.data.redis.password", URLDecoder.decode(pass, StandardCharsets.UTF_8));
                    }
                }
            } catch (IllegalArgumentException ignored) {
                // Leave untouched
            }
        }
    }

    private String trimValue(String val) {
        if (val == null) return null;
        String t = val.trim();
        if (t.length() >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
            t = t.substring(1, t.length() - 1).trim();
        }
        return t.isEmpty() ? null : t;
    }

    private boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 10;
    }
}

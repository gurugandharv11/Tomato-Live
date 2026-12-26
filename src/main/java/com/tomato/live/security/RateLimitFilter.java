package com.tomato.live.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.response.ApiErrorResponse;
import com.tomato.live.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Distributed Redis-backed fixed-window per-IP rate limiter for sensitive API routes,
 * with automatic local fallback when Redis is unavailable or disabled in tests.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private final AppProperties.RateLimit props;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final Map<String, WindowCounter> localBuckets = new ConcurrentHashMap<>();

    public RateLimitFilter(AppProperties.RateLimit props,
                           ObjectMapper objectMapper,
                           ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this.props = props;
        this.objectMapper = objectMapper;
        this.redisTemplateProvider = redisTemplateProvider;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (!props.enabled()) {
            filterChain.doFilter(request, response);
            return;
        }

        String path = request.getRequestURI();
        int limit = resolveLimit(path);
        if (limit <= 0) {
            filterChain.doFilter(request, response);
            return;
        }

        long minuteBucket = Instant.now().getEpochSecond() / 60;
        String key = "tomato:ratelimit:" + resolveGroup(path) + ":" + clientIp(request) + ":" + minuteBucket;
        long current = incrementCounter(key, minuteBucket);

        response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(Math.max(0, limit - current)));

        if (current > limit) {
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            objectMapper.writeValue(response.getWriter(),
                    ApiErrorResponse.of("Rate limit exceeded. Please retry shortly.", "RATE_LIMIT_EXCEEDED"));
            return;
        }

        filterChain.doFilter(request, response);
    }

    private long incrementCounter(String key, long minuteBucket) {
        StringRedisTemplate redis = redisTemplateProvider.getIfAvailable();
        if (redis != null) {
            try {
                Long val = redis.opsForValue().increment(key);
                if (val != null && val == 1L) {
                    redis.expire(key, Duration.ofSeconds(120));
                }
                if (val != null) return val;
            } catch (Exception ignored) {
                // Fall back to local counter so transient Redis hiccups don't fail legitimate traffic
            }
        }
        if (localBuckets.size() > 10_000) {
            long minValid = minuteBucket - 2;
            localBuckets.entrySet().removeIf(e -> e.getValue().minuteBucket < minValid);
        }
        return localBuckets.computeIfAbsent(key, k -> new WindowCounter(minuteBucket)).count.incrementAndGet();
    }

    private int resolveLimit(String path) {
        if (path.startsWith("/api/auth/")) return props.authRequestsPerMinute();
        if (path.equals("/api/orders")) return props.orderRequestsPerMinute();
        if (path.equals("/api/payments/webhook")) return props.webhookRequestsPerMinute();
        if (path.equals("/api/support/ask")) return props.supportRequestsPerMinute();
        return -1;
    }

    private String resolveGroup(String path) {
        if (path.startsWith("/api/auth/")) return "auth";
        if (path.equals("/api/orders")) return "orders";
        if (path.equals("/api/payments/webhook")) return "webhook";
        if (path.equals("/api/support/ask")) return "support";
        return "default";
    }

    private String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    private static final class WindowCounter {
        final long minuteBucket;
        final AtomicInteger count = new AtomicInteger(0);
        WindowCounter(long minuteBucket) { this.minuteBucket = minuteBucket; }
    }
}

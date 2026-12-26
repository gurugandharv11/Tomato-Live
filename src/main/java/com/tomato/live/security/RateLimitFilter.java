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
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Distributed Redis-backed fixed-window rate limiter with automatic local fallback.
 * - Authenticated order creation (POST /api/orders) is limited per authenticated user ID (>= 1000/min).
 * - Unauthenticated/sensitive endpoints are limited per client IP.
 * - X-Forwarded-For is honored ONLY when the immediate remote address matches app.rate-limit.trusted-proxies.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private final AppProperties.RateLimit props;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final List<String> trustedProxyEntries;
    private final Map<String, WindowCounter> localBuckets = new ConcurrentHashMap<>();

    public RateLimitFilter(AppProperties.RateLimit props,
                           ObjectMapper objectMapper,
                           ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this.props = props;
        this.objectMapper = objectMapper;
        this.redisTemplateProvider = redisTemplateProvider;
        this.trustedProxyEntries = props.trustedProxies() == null
                ? List.of()
                : Arrays.stream(props.trustedProxies().split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .toList();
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
        String method = request.getMethod();
        boolean isOrderCreate = path.equals("/api/orders") && "POST".equalsIgnoreCase(method);
        UserPrincipal principal = resolveAuthenticatedPrincipal();

        int limit;
        String group;
        String identity;

        if (isOrderCreate && principal != null) {
            group = "orders_user";
            identity = "user:" + principal.userId();
            limit = props.effectiveOrderUserLimit();
        } else {
            limit = resolveIpLimit(path, method);
            if (limit <= 0) {
                filterChain.doFilter(request, response);
                return;
            }
            group = resolveGroup(path);
            identity = "ip:" + clientIp(request);
        }

        long minuteBucket = Instant.now().getEpochSecond() / 60;
        String key = "tomato:ratelimit:" + group + ":" + identity + ":" + minuteBucket;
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

    private UserPrincipal resolveAuthenticatedPrincipal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof UserPrincipal principal) {
            return principal;
        }
        return null;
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

    private int resolveIpLimit(String path, String method) {
        if (path.startsWith("/api/auth/")) return props.authRequestsPerMinute();
        if (path.equals("/api/orders") && "POST".equalsIgnoreCase(method)) return props.orderRequestsPerMinute();
        if (path.equals("/api/payments/webhook")) return props.webhookRequestsPerMinute();
        if (path.equals("/api/support/ask")) return props.supportRequestsPerMinute();
        return -1;
    }

    private String resolveGroup(String path) {
        if (path.startsWith("/api/auth/")) return "auth";
        if (path.equals("/api/orders")) return "orders_ip";
        if (path.equals("/api/payments/webhook")) return "webhook";
        if (path.equals("/api/support/ask")) return "support";
        return "default";
    }

    String clientIp(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        if (trustedProxyEntries.isEmpty() || !isTrustedProxy(remoteAddr)) {
            return remoteAddr;
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded == null || forwarded.isBlank()) {
            return remoteAddr;
        }
        // Walk right-to-left skipping explicitly trusted proxies; return first untrusted hop.
        String[] hops = forwarded.split(",");
        for (int i = hops.length - 1; i >= 0; i--) {
            String hop = hops[i].trim();
            if (!hop.isEmpty() && !isTrustedProxy(hop)) {
                return hop;
            }
        }
        return remoteAddr;
    }

    private boolean isTrustedProxy(String ip) {
        if (ip == null || ip.isBlank()) return false;
        for (String entry : trustedProxyEntries) {
            if (entry.equals(ip)) return true;
            if (entry.contains("/") && matchesCidr(ip, entry)) return true;
        }
        return false;
    }

    private boolean matchesCidr(String ip, String cidr) {
        try {
            String[] parts = cidr.split("/", 2);
            int prefixLen = Integer.parseInt(parts[1]);
            byte[] addrBytes = InetAddress.getByName(ip).getAddress();
            byte[] netBytes = InetAddress.getByName(parts[0]).getAddress();
            if (addrBytes.length != netBytes.length) return false;
            int fullBytes = prefixLen / 8;
            int remBits = prefixLen % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (addrBytes[i] != netBytes[i]) return false;
            }
            if (remBits > 0) {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                return (addrBytes[fullBytes] & mask) == (netBytes[fullBytes] & mask);
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static final class WindowCounter {
        final long minuteBucket;
        final AtomicInteger count = new AtomicInteger(0);
        WindowCounter(long minuteBucket) { this.minuteBucket = minuteBucket; }
    }
}

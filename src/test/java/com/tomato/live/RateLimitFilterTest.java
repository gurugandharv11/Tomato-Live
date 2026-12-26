package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.config.AppProperties;
import com.tomato.live.security.RateLimitFilter;
import com.tomato.live.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RateLimitFilterTest {

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @SuppressWarnings("unchecked")
    private RateLimitFilter buildFilter(int authLimit, int orderIpLimit, int orderUserLimit, String trustedProxies) {
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        AppProperties.RateLimit props = new AppProperties.RateLimit(
                true, authLimit, orderIpLimit, orderUserLimit, 300, 40, trustedProxies
        );
        return new RateLimitFilter(props, new ObjectMapper().registerModule(new JavaTimeModule()), provider);
    }

    private void authenticateAs(UUID userId, Role role) {
        UserPrincipal principal = new UserPrincipal(userId, userId + "@tomato.test", role, userId);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @Test
    @DisplayName("Authenticated order rate limit enforces per-user boundary and isolates users")
    void perUserOrderLimitAndIsolation() throws Exception {
        RateLimitFilter filter = buildFilter(60, 10, 3, "");
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();

        authenticateAs(userA, Role.CUSTOMER);
        for (int i = 0; i < 3; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/orders");
            req.setRemoteAddr("203.0.113.10");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
            assertThat(res.getHeader("X-RateLimit-Limit")).isEqualTo("3");
        }
        // 4th request for userA hits 429
        MockHttpServletRequest reqA4 = new MockHttpServletRequest("POST", "/api/orders");
        reqA4.setRemoteAddr("203.0.113.10");
        MockHttpServletResponse resA4 = new MockHttpServletResponse();
        filter.doFilter(reqA4, resA4, new MockFilterChain());
        assertThat(resA4.getStatus()).isEqualTo(429);

        // User B from the SAME IP is completely isolated and succeeds
        authenticateAs(userB, Role.CUSTOMER);
        MockHttpServletRequest reqB1 = new MockHttpServletRequest("POST", "/api/orders");
        reqB1.setRemoteAddr("203.0.113.10");
        MockHttpServletResponse resB1 = new MockHttpServletResponse();
        filter.doFilter(reqB1, resB1, new MockFilterChain());
        assertThat(resB1.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("Authenticated user supports >= 1000 order creation requests/minute")
    void supportsThousandPlusOrdersPerMinutePerUser() throws Exception {
        RateLimitFilter filter = buildFilter(60, 120, 1200, "");
        authenticateAs(UUID.randomUUID(), Role.CUSTOMER);
        for (int i = 0; i < 1000; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/orders");
            req.setRemoteAddr("198.51.100.5");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("Untrusted client cannot spoof X-Forwarded-For to bypass IP rate limit")
    void blocksXForwardedForSpoofing() throws Exception {
        RateLimitFilter filter = buildFilter(2, 120, 1200, "");
        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
            req.setRemoteAddr("203.0.113.99");
            req.addHeader("X-Forwarded-For", "1.1.1." + i);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }
        MockHttpServletRequest spoofed = new MockHttpServletRequest("POST", "/api/auth/login");
        spoofed.setRemoteAddr("203.0.113.99");
        spoofed.addHeader("X-Forwarded-For", "8.8.8.8");
        MockHttpServletResponse spoofRes = new MockHttpServletResponse();
        filter.doFilter(spoofed, spoofRes, new MockFilterChain());
        assertThat(spoofRes.getStatus()).isEqualTo(429);
    }

    @Test
    @DisplayName("Trusted reverse proxy CIDR honors real client IP right-to-left")
    void honorsTrustedProxyRightToLeft() throws Exception {
        RateLimitFilter filter = buildFilter(2, 120, 1200, "10.0.0.0/8,172.16.0.1");
        // Attacker injects fake left-most IP; real client IP is 198.51.100.77 before trusted hop 172.16.0.1
        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
            req.setRemoteAddr("10.1.2.3");
            req.addHeader("X-Forwarded-For", "9.9.9." + i + ", 198.51.100.77, 172.16.0.1");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }
        MockHttpServletRequest third = new MockHttpServletRequest("POST", "/api/auth/login");
        third.setRemoteAddr("10.1.2.3");
        third.addHeader("X-Forwarded-For", "7.7.7.7, 198.51.100.77, 172.16.0.1");
        MockHttpServletResponse thirdRes = new MockHttpServletResponse();
        filter.doFilter(third, thirdRes, new MockFilterChain());
        assertThat(thirdRes.getStatus()).isEqualTo(429);
    }
}

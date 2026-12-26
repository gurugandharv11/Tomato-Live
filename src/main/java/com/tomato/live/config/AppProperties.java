package com.tomato.live.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({
        AppProperties.Security.class,
        AppProperties.Payment.class,
        AppProperties.Dispatch.class,
        AppProperties.Eval.class,
        AppProperties.Ai.class,
        AppProperties.RateLimit.class
})
public class AppProperties {

    @ConfigurationProperties(prefix = "app.security")
    public record Security(
            String jwtSecret,
            long jwtExpirationMs,
            String frontendOrigin
    ) {}

    @ConfigurationProperties(prefix = "app.payment")
    public record Payment(
            String webhookSecret,
            long webhookToleranceSeconds
    ) {}

    @ConfigurationProperties(prefix = "app.dispatch")
    public record Dispatch(
            int offerTtlSeconds,
            int riderOfflineSeconds,
            double searchRadiusKm,
            int maxCandidates,
            String streamKey,
            String dlqStreamKey,
            String consumerGroup,
            int maxDeliveryAttempts,
            int pendingClaimIdleSeconds,
            int expiredRiderCooldownSeconds,
            int maxDispatchAttemptsPerOrder,
            double avgSpeedKmph,
            boolean enableWorker,
            boolean enableScheduler,
            long workerPollIntervalMs,
            long expiryCheckIntervalMs,
            long offlineCheckIntervalMs
    ) {
        public String effectiveDlqKey() {
            return (dlqStreamKey == null || dlqStreamKey.isBlank()) ? streamKey + ":dlq" : dlqStreamKey;
        }
        public int effectiveMaxAttempts() {
            return maxDeliveryAttempts > 0 ? maxDeliveryAttempts : 5;
        }
        public int effectivePendingIdleSeconds() {
            return pendingClaimIdleSeconds > 0 ? pendingClaimIdleSeconds : 15;
        }
        public int effectiveExpiredRiderCooldownSeconds() {
            return expiredRiderCooldownSeconds > 0 ? expiredRiderCooldownSeconds : 60;
        }
        public int effectiveMaxDispatchAttemptsPerOrder() {
            return maxDispatchAttemptsPerOrder > 0 ? maxDispatchAttemptsPerOrder : 20;
        }
    }

    @ConfigurationProperties(prefix = "app.eval")
    public record Eval(
            boolean mode
    ) {}

    @ConfigurationProperties(prefix = "app.ai")
    public record Ai(
            String apiKey,
            String model,
            String baseUrl,
            int timeoutSeconds
    ) {}

    @ConfigurationProperties(prefix = "app.rate-limit")
    public record RateLimit(
            boolean enabled,
            int authRequestsPerMinute,
            int orderRequestsPerMinute,
            int orderUserRequestsPerMinute,
            int webhookRequestsPerMinute,
            int supportRequestsPerMinute,
            String trustedProxies
    ) {
        public int effectiveOrderUserLimit() {
            return orderUserRequestsPerMinute > 0 ? orderUserRequestsPerMinute : 1200;
        }
    }
}

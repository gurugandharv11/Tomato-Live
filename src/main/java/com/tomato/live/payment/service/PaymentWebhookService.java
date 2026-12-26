package com.tomato.live.payment.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.exception.ApiException;
import com.tomato.live.common.util.GeoMath;
import com.tomato.live.config.AppProperties;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.PaymentStatus;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.payment.entity.Payment;
import com.tomato.live.payment.entity.PaymentWebhookEvent;
import com.tomato.live.payment.repository.PaymentRepository;
import com.tomato.live.payment.repository.PaymentWebhookEventRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

@Service
public class PaymentWebhookService {

    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookService.class);
    private static final String HMAC_ALG = "HmacSHA256";

    private final AppProperties.Payment paymentProps;
    private final ObjectMapper objectMapper;
    private final PaymentWebhookEventRepository webhookEventRepository;
    private final PaymentRepository paymentRepository;
    private final OrderRepository orderRepository;
    private final TransactionTemplate txTemplate;
    private final Counter webhookSuccessCounter;
    private final Counter webhookFailureCounter;

    public PaymentWebhookService(AppProperties.Payment paymentProps,
                                 ObjectMapper objectMapper,
                                 PaymentWebhookEventRepository webhookEventRepository,
                                 PaymentRepository paymentRepository,
                                 OrderRepository orderRepository,
                                 PlatformTransactionManager transactionManager,
                                 MeterRegistry meterRegistry) {
        this.paymentProps = paymentProps;
        this.objectMapper = objectMapper;
        this.webhookEventRepository = webhookEventRepository;
        this.paymentRepository = paymentRepository;
        this.orderRepository = orderRepository;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.webhookSuccessCounter = Counter.builder("tomato.payment.webhook.success")
                .description("Verified payment webhooks processed").register(meterRegistry);
        this.webhookFailureCounter = Counter.builder("tomato.payment.webhook.failures")
                .description("Rejected or failed payment webhooks").register(meterRegistry);
    }

    /**
     * Non-transactional outer boundary verifies HMAC/timestamp/JSON BEFORE acquiring DB connections,
     * and handles concurrent UNIQUE(event_id) violations cleanly outside the aborted PostgreSQL TX.
     */
    public Map<String, Object> processWebhook(String rawBody, String signatureHeader) {
        try {
            if (rawBody == null || rawBody.isBlank()) {
                throw ApiException.badRequest("EMPTY_BODY", "Webhook body cannot be empty");
            }
            if (signatureHeader == null || signatureHeader.isBlank()) {
                throw ApiException.unauthorized("MISSING_SIGNATURE", "Missing X-Signature header");
            }

            ParsedSignature parsed = parseSignatureHeader(signatureHeader);
            verifyTimestamp(parsed.timestampSeconds());
            verifyHmacSignature(parsed.timestampSeconds(), rawBody, parsed.signatureHex());

            JsonNode root;
            try {
                root = objectMapper.readTree(rawBody);
            } catch (Exception ex) {
                throw ApiException.badRequest("INVALID_JSON", "Malformed webhook JSON payload");
            }

            String eventId = textOrThrow(root, "id", "MISSING_EVENT_ID");
            String eventType = textOrThrow(root, "type", "MISSING_EVENT_TYPE");
            JsonNode data = root.path("data");
            if (data.isMissingNode() || !data.isObject()) {
                throw ApiException.badRequest("INVALID_DATA", "Webhook payload must contain data object");
            }
            String orderIdRaw = textOrThrow(data, "order_id", "MISSING_ORDER_ID");
            UUID orderId = GeoMath.parseUuid(orderIdRaw, "order_id");
            if (!data.hasNonNull("amount") || !data.get("amount").isNumber()) {
                throw ApiException.badRequest("INVALID_AMOUNT", "Payment amount must be provided as a number");
            }
            BigDecimal webhookAmount = data.get("amount").decimalValue();
            String payloadHash = sha256Hex(rawBody);

            Map<String, Object> result;
            try {
                result = txTemplate.execute(status -> persistVerifiedWebhook(
                        eventId, eventType, orderId, webhookAmount, payloadHash, parsed.timestampSeconds()));
            } catch (DataIntegrityViolationException ex) {
                throw ApiException.conflict("WEBHOOK_REPLAY", "Webhook event has already been processed");
            }
            webhookSuccessCounter.increment();
            return result;
        } catch (RuntimeException ex) {
            webhookFailureCounter.increment();
            throw ex;
        }
    }

    private Map<String, Object> persistVerifiedWebhook(String eventId,
                                                       String eventType,
                                                       UUID orderId,
                                                       BigDecimal webhookAmount,
                                                       String payloadHash,
                                                       long signatureTs) {
        if (webhookEventRepository.existsByEventId(eventId)) {
            throw ApiException.conflict("WEBHOOK_REPLAY", "Webhook event has already been processed");
        }

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Referenced order not found"));

        if (webhookAmount.compareTo(order.getTotal()) != 0) {
            throw ApiException.badRequest("AMOUNT_MISMATCH",
                    "Payment amount does not match server-calculated order total");
        }

        PaymentWebhookEvent event = new PaymentWebhookEvent(
                UUID.randomUUID(), eventId, eventType, orderId, payloadHash, signatureTs, "PROCESSED");
        webhookEventRepository.saveAndFlush(event);

        Instant now = Instant.now();
        Payment payment = paymentRepository.findByOrderId(orderId)
                .orElseGet(() -> new Payment(UUID.randomUUID(), orderId, order.getTotal(), PaymentStatus.PENDING));

        if ("payment.succeeded".equalsIgnoreCase(eventType)) {
            payment.markSucceeded(eventId, now);
            order.setPaymentStatus(PaymentStatus.SUCCEEDED);
            paymentRepository.save(payment);
            orderRepository.save(order);
            log.info("Verified payment.succeeded webhook eventId={} orderId={}", eventId, orderId);
        } else if ("payment.failed".equalsIgnoreCase(eventType)) {
            if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                payment.markFailed(eventId, now);
                order.setPaymentStatus(PaymentStatus.FAILED);
                paymentRepository.save(payment);
                orderRepository.save(order);
            }
            log.info("Processed payment.failed webhook eventId={} orderId={}", eventId, orderId);
        } else {
            log.info("Ignored unsupported webhook type={} eventId={}", eventType, eventId);
        }

        return Map.of(
                "received", true,
                "event_id", eventId,
                "order_id", orderId.toString(),
                "payment_status", order.getPaymentStatus().name()
        );
    }

    public String computeSignature(long timestampSeconds, String rawBody) {
        try {
            String secret = paymentProps.webhookSecret();
            if (secret == null || secret.isBlank()) {
                throw new IllegalStateException("PAYMENT_WEBHOOK_SECRET is not configured");
            }
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALG));
            String signedPayload = timestampSeconds + "." + rawBody;
            byte[] digest = mac.doFinal(signedPayload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute HMAC signature", ex);
        }
    }

    private ParsedSignature parseSignatureHeader(String header) {
        String tsValue = null;
        String v1Value = null;
        for (String part : header.split(",")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0) continue;
            String k = trimmed.substring(0, eq).trim();
            String v = trimmed.substring(eq + 1).trim();
            if ("t".equals(k)) tsValue = v;
            else if ("v1".equals(k)) v1Value = v;
        }
        if (tsValue == null || v1Value == null || v1Value.isBlank()) {
            throw ApiException.unauthorized("INVALID_SIGNATURE_HEADER",
                    "X-Signature must follow format t=<unix_seconds>,v1=<hex_hmac>");
        }
        long ts;
        try {
            ts = Long.parseLong(tsValue);
        } catch (NumberFormatException ex) {
            throw ApiException.unauthorized("INVALID_SIGNATURE_TIMESTAMP", "Signature timestamp must be unix seconds");
        }
        return new ParsedSignature(ts, v1Value.toLowerCase());
    }

    private void verifyTimestamp(long timestampSeconds) {
        long nowSeconds = Instant.now().getEpochSecond();
        long skew = Math.abs(nowSeconds - timestampSeconds);
        if (skew > paymentProps.webhookToleranceSeconds()) {
            throw ApiException.unauthorized("STALE_WEBHOOK",
                    "Webhook timestamp is outside the allowed tolerance window");
        }
    }

    private void verifyHmacSignature(long timestampSeconds, String rawBody, String providedHex) {
        String expectedHex = computeSignature(timestampSeconds, rawBody);
        byte[] expectedBytes = expectedHex.getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = providedHex.getBytes(StandardCharsets.UTF_8);
        // Constant-time comparison to defeat timing side-channels
        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Webhook signature verification failed");
        }
    }

    private String textOrThrow(JsonNode node, String field, String code) {
        JsonNode child = node.path(field);
        if (child.isMissingNode() || child.isNull() || child.asText().isBlank()) {
            throw ApiException.badRequest(code, "Missing required webhook field: " + field);
        }
        return child.asText().trim();
    }

    private String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            return "";
        }
    }

    private record ParsedSignature(long timestampSeconds, String signatureHex) {}
}

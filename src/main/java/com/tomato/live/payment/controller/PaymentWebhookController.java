package com.tomato.live.payment.controller;

import com.tomato.live.payment.service.PaymentWebhookService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "HMAC-SHA256 signed payment webhook endpoint")
public class PaymentWebhookController {

    private final PaymentWebhookService webhookService;

    public PaymentWebhookController(PaymentWebhookService webhookService) {
        this.webhookService = webhookService;
    }

    @PostMapping("/webhook")
    @Operation(summary = "Receive and verify signed payment webhook events using the exact raw request body")
    public ResponseEntity<Map<String, Object>> handleWebhook(
            HttpServletRequest request,
            @RequestHeader(value = "X-Signature", required = false) String signatureHeader
    ) throws IOException {
        // Read exact raw request bytes without JSON deserialization/re-serialization
        String rawBody = new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return ResponseEntity.ok(webhookService.processWebhook(rawBody, signatureHeader));
    }
}

package com.tomato.live.support.controller;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.live.security.UserPrincipal;
import com.tomato.live.support.service.AiSupportService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/support")
@Tag(name = "AI Support", description = "Database-grounded AI order support with OpenAI tool calling")
public class SupportController {

    private final AiSupportService supportService;

    public SupportController(AiSupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'ADMIN')")
    @Operation(summary = "Ask a question about an order using real database records and live tracking signals")
    public ResponseEntity<Map<String, Object>> ask(
            @Valid @RequestBody SupportAskRequest request,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        return ResponseEntity.ok(supportService.ask(request.orderId(), request.question(), principal));
    }

    public record SupportAskRequest(
            @NotNull(message = "orderId is required")
            @JsonAlias({"order_id", "orderId"})
            UUID orderId,

            @NotBlank(message = "question is required")
            String question
    ) {}
}

package com.tomato.live.notification.controller;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.live.notification.service.OpsPlatformService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Operations Command Center, Fleet Map, Orders/Riders Tables,
 * Dispatch Monitoring, System Health, and AI Operations Assistant APIs.
 * Strictly restricted to ADMIN role.
 */
@RestController
@RequestMapping("/api/ops")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Operations Dashboard", description = "Live dispatch, rider utilization, fleet map, system health, and ops assistant APIs")
public class OpsDashboardController {

    private final OpsPlatformService opsPlatformService;

    public OpsDashboardController(OpsPlatformService opsPlatformService) {
        this.opsPlatformService = opsPlatformService;
    }

    @GetMapping("/dashboard")
    @Operation(summary = "Return aggregated operational KPIs for orders, riders, dispatch, and SSE")
    public ResponseEntity<Map<String, Object>> dashboard() {
        return ResponseEntity.ok(opsPlatformService.buildDashboard());
    }

    @GetMapping("/metrics")
    @Operation(summary = "Alias for operational metrics summary")
    public ResponseEntity<Map<String, Object>> metrics() {
        return ResponseEntity.ok(opsPlatformService.buildDashboard());
    }

    @GetMapping("/orders")
    @Operation(summary = "Server-side filtered and paginated order listing for operations")
    public ResponseEntity<Map<String, Object>> listOrders(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String paymentStatus,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return ResponseEntity.ok(opsPlatformService.listOrders(status, paymentStatus, q, page, size));
    }

    @GetMapping("/orders/{id}/timeline")
    @Operation(summary = "Fetch full order detail, items, status history timeline, offers, and assignment")
    public ResponseEntity<Map<String, Object>> orderTimeline(@PathVariable UUID id) {
        return ResponseEntity.ok(opsPlatformService.getOrderTimeline(id));
    }

    @GetMapping("/riders")
    @Operation(summary = "List riders enriched with live Redis GEO coordinates, heartbeat age, and total deliveries")
    public ResponseEntity<List<Map<String, Object>>> listRiders(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String q
    ) {
        return ResponseEntity.ok(opsPlatformService.listRiders(status, q));
    }

    @GetMapping("/map")
    @Operation(summary = "Return live rider GPS positions, restaurants, and active delivery coordinates")
    public ResponseEntity<Map<String, Object>> liveMap() {
        return ResponseEntity.ok(opsPlatformService.buildLiveMap());
    }

    @GetMapping("/dispatch")
    @Operation(summary = "Return delivery offers, assignment history, and dispatch event attempts")
    public ResponseEntity<Map<String, Object>> dispatchMonitor(
            @RequestParam(required = false) String status
    ) {
        return ResponseEntity.ok(opsPlatformService.buildDispatchMonitor(status));
    }

    @GetMapping("/system-health")
    @Operation(summary = "Return live PostgreSQL, Redis, Redis Streams, worker, SSE, and recent error telemetry")
    public ResponseEntity<Map<String, Object>> systemHealth() {
        return ResponseEntity.ok(opsPlatformService.buildSystemHealth());
    }

    @GetMapping("/notifications")
    @Operation(summary = "Return recent operational dispatch alerts")
    public ResponseEntity<List<Map<String, Object>>> notifications() {
        return ResponseEntity.ok(opsPlatformService.recentNotifications());
    }

    @GetMapping("/delays/summary")
    @Operation(summary = "Summarize active delay reasons and restaurants causing delays from real DB events")
    public ResponseEntity<Map<String, Object>> delaysSummary() {
        return ResponseEntity.ok(opsPlatformService.summarizeDelays());
    }

    @PostMapping("/assistant")
    @Operation(summary = "Query the database-grounded AI operations assistant")
    public ResponseEntity<Map<String, Object>> assistant(@Valid @RequestBody OpsAssistantRequest request) {
        return ResponseEntity.ok(opsPlatformService.askOpsAssistant(request.question(), request.orderId()));
    }

    public record OpsAssistantRequest(
            @NotBlank(message = "question is required")
            String question,
            @JsonAlias({"order_id", "orderId"})
            UUID orderId
    ) {}
}

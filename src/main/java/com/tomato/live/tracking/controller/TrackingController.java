package com.tomato.live.tracking.controller;

import com.tomato.live.common.exception.ApiException;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.order.service.OrderService;
import com.tomato.live.security.UserPrincipal;
import com.tomato.live.tracking.dto.TrackingEvent;
import com.tomato.live.tracking.service.EtaService;
import com.tomato.live.tracking.service.TrackingSseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Live Tracking", description = "Server-Sent Events (SSE) live delivery tracking and ETA stream")
public class TrackingController {

    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final EtaService etaService;
    private final TrackingSseService sseService;

    public TrackingController(OrderRepository orderRepository,
                              OrderService orderService,
                              EtaService etaService,
                              TrackingSseService sseService) {
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.etaService = etaService;
        this.sseService = sseService;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Subscribe to live rider location, order status, and ETA updates via SSE (supports Last-Event-ID)")
    public SseEmitter trackOrder(
            @PathVariable UUID id,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            @AuthenticationPrincipal UserPrincipal principal,
            HttpServletResponse response
    ) {
        Order order = orderRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));

        // Strictly allow only order owner (CUSTOMER) or ADMIN per assignment requirement
        boolean isAdmin = principal.role().name().equals("ADMIN");
        if (!isAdmin) {
            if (!principal.role().name().equals("CUSTOMER")) {
                throw ApiException.forbidden("TRACKING_ACCESS_DENIED", "Only the order owner or admin can subscribe to live tracking");
            }
            orderService.enforceReadAuthorization(order, principal);
        }

        // Prevent reverse proxies (Render, Nginx, Cloudflare) from buffering SSE frames
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");

        TrackingEvent initialSnapshot = etaService.buildSnapshot(order);
        return sseService.subscribe(id, initialSnapshot, lastEventId);
    }
}

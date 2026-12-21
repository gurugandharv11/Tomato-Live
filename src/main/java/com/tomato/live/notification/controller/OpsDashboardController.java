package com.tomato.live.notification.controller;

import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DeliveryAssignmentRepository;
import com.tomato.live.dispatch.repository.DeliveryOfferRepository;
import com.tomato.live.dispatch.repository.DispatchEventRepository;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.rider.entity.RiderStatus;
import com.tomato.live.rider.repository.RiderRepository;
import com.tomato.live.tracking.service.TrackingSseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bonus feature: Operations dashboard & dispatch metrics API.
 */
@RestController
@RequestMapping("/api/ops")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Operations Dashboard", description = "Live dispatch, rider utilization, and order lifecycle metrics")
public class OpsDashboardController {

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DeliveryOfferRepository offerRepository;
    private final DeliveryAssignmentRepository assignmentRepository;
    private final DispatchEventRepository dispatchEventRepository;
    private final TrackingSseService trackingSseService;

    public OpsDashboardController(OrderRepository orderRepository,
                                  RiderRepository riderRepository,
                                  DeliveryOfferRepository offerRepository,
                                  DeliveryAssignmentRepository assignmentRepository,
                                  DispatchEventRepository dispatchEventRepository,
                                  TrackingSseService trackingSseService) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.assignmentRepository = assignmentRepository;
        this.dispatchEventRepository = dispatchEventRepository;
        this.trackingSseService = trackingSseService;
    }

    @GetMapping("/dashboard")
    @Operation(summary = "Return aggregated operational metrics for orders, riders, and dispatch")
    public ResponseEntity<Map<String, Object>> dashboard() {
        Map<String, Long> ordersByStatus = new LinkedHashMap<>();
        for (OrderStatus status : OrderStatus.values()) {
            ordersByStatus.put(status.name(), orderRepository.countByStatus(status));
        }

        long onlineRiders = riderRepository.countByStatusIn(List.of(RiderStatus.ONLINE, RiderStatus.BUSY));
        long unassignedReady = orderRepository.countByStatusAndAssignedRiderIdIsNull(OrderStatus.READY);
        double surgeRatio = onlineRiders > 0 ? Math.max(1.0, (double) unassignedReady / onlineRiders) : 1.0;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("timestamp", Instant.now().toString());
        result.put("ordersByStatus", ordersByStatus);
        result.put("unassignedReadyOrders", unassignedReady);
        result.put("activeRiders", onlineRiders);
        result.put("totalRiders", riderRepository.count());
        result.put("surgeMultiplier", Math.round(surgeRatio * 100.0) / 100.0);
        result.put("offers", Map.of(
                "pending", offerRepository.countByStatus(OfferStatus.PENDING),
                "accepted", offerRepository.countByStatus(OfferStatus.ACCEPTED),
                "expired", offerRepository.countByStatus(OfferStatus.EXPIRED),
                "cancelled", offerRepository.countByStatus(OfferStatus.CANCELLED)
        ));
        result.put("assignments", Map.of(
                "active", assignmentRepository.countByStatus("ACTIVE"),
                "completed", assignmentRepository.countByStatus("COMPLETED")
        ));
        result.put("dispatchEvents", Map.of(
                "dispatched", dispatchEventRepository.countByStatus("DISPATCHED"),
                "assigned", dispatchEventRepository.countByStatus("ASSIGNED"),
                "exhausted", dispatchEventRepository.countByStatus("EXHAUSTED")
        ));
        result.put("activeSseSubscribers", trackingSseService.activeSubscriberCount());
        return ResponseEntity.ok(result);
    }

    @GetMapping("/metrics")
    @Operation(summary = "Alias for operational metrics summary")
    public ResponseEntity<Map<String, Object>> metrics() {
        return dashboard();
    }
}

package com.tomato.live.support.service;

import com.tomato.live.common.exception.ApiException;
import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.dispatch.entity.DeliveryOffer;
import com.tomato.live.dispatch.entity.DispatchEvent;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DeliveryOfferRepository;
import com.tomato.live.dispatch.repository.DispatchEventRepository;
import com.tomato.live.location.service.RiderGeoPoint;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.entity.PaymentStatus;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.security.UserPrincipal;
import com.tomato.live.tracking.service.EtaService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Real database-backed backend tools invoked by OpenAI tool/function calling
 * (and by the deterministic fallback when OpenAI is unavailable).
 */
@Service
public class SupportToolsService {

    private final OrderRepository orderRepository;
    private final CustomerRepository customerRepository;
    private final RiderLocationStore locationStore;
    private final DeliveryOfferRepository offerRepository;
    private final DispatchEventRepository dispatchEventRepository;
    private final EtaService etaService;

    public SupportToolsService(OrderRepository orderRepository,
                               CustomerRepository customerRepository,
                               RiderLocationStore locationStore,
                               DeliveryOfferRepository offerRepository,
                               DispatchEventRepository dispatchEventRepository,
                               EtaService etaService) {
        this.orderRepository = orderRepository;
        this.customerRepository = customerRepository;
        this.locationStore = locationStore;
        this.offerRepository = offerRepository;
        this.dispatchEventRepository = dispatchEventRepository;
        this.etaService = etaService;
    }

    @Transactional(readOnly = true)
    public Order verifyOwnershipAndLoad(UUID orderId, UserPrincipal principal) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));

        if (principal.role().name().equals("ADMIN")) {
            return order;
        }
        Customer customer = customerRepository.findByUserId(principal.userId())
                .orElseThrow(() -> ApiException.forbidden("ORDER_ACCESS_DENIED", "You are not authorized to query this order"));
        if (!order.getCustomerId().equals(customer.getId())) {
            throw ApiException.forbidden("ORDER_ACCESS_DENIED", "You can only ask support about your own orders");
        }
        return order;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getOrderDetails(UUID orderId, UUID customerId, boolean isAdmin) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return Map.of("available", false, "reason", "ORDER_NOT_FOUND");
        }
        if (!isAdmin && !order.getCustomerId().equals(customerId)) {
            return Map.of("available", false, "reason", "ORDER_ACCESS_DENIED");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("available", true);
        result.put("orderId", order.getId().toString());
        result.put("status", order.getStatus().name());
        result.put("paymentStatus", order.getPaymentStatus().name());
        result.put("total", order.getTotal());
        result.put("assignedRiderId", order.getAssignedRiderId() != null ? order.getAssignedRiderId().toString() : null);
        result.put("placedAt", order.getPlacedAt().toString());
        result.put("acceptedAt", order.getAcceptedAt() != null ? order.getAcceptedAt().toString() : null);
        result.put("readyAt", order.getReadyAt() != null ? order.getReadyAt().toString() : null);
        result.put("pickedUpAt", order.getPickedUpAt() != null ? order.getPickedUpAt().toString() : null);
        result.put("deliveredAt", order.getDeliveredAt() != null ? order.getDeliveredAt().toString() : null);
        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getRiderLocation(UUID orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null || order.getAssignedRiderId() == null) {
            return Map.of("available", false, "message", "No rider is currently assigned to this order");
        }
        Optional<RiderGeoPoint> pointOpt = locationStore.getLocation(order.getAssignedRiderId());
        if (pointOpt.isEmpty()) {
            return Map.of("available", false,
                    "riderId", order.getAssignedRiderId().toString(),
                    "message", "Live rider GPS location is currently unavailable");
        }
        RiderGeoPoint pt = pointOpt.get();
        long ageSeconds = Duration.between(pt.lastSeenAt(), Instant.now()).getSeconds();
        return Map.of(
                "available", true,
                "riderId", pt.riderId().toString(),
                "lat", pt.lat(),
                "lng", pt.lng(),
                "lastSeenAt", pt.lastSeenAt().toString(),
                "ageSeconds", Math.max(0, ageSeconds)
        );
    }

    @Transactional(readOnly = true)
    public Map<String, Object> calculateOrderETA(UUID orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return Map.of("available", false, "message", "Order not found");
        }
        Double lat = null;
        Double lng = null;
        if (order.getAssignedRiderId() != null) {
            Optional<RiderGeoPoint> pt = locationStore.getLocation(order.getAssignedRiderId());
            if (pt.isPresent()) {
                lat = pt.get().lat();
                lng = pt.get().lng();
            }
        }
        Integer eta = etaService.calculateEtaMinutes(order, lat, lng);
        if (eta == null) {
            return Map.of("available", false, "message", "ETA cannot be calculated from currently available data");
        }
        return Map.of("available", true, "etaMinutes", eta, "basedOnLiveRiderGps", lat != null && lng != null);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> classifyDelayReason(UUID orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return Map.of("category", DelayCategory.UNKNOWN.name(), "explanation", "Order not found");
        }
        Instant now = Instant.now();

        if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED && order.getStatus() == OrderStatus.PLACED) {
            return Map.of("category", DelayCategory.PAYMENT_DELAY.name(),
                    "explanation", "Order is waiting for verified payment confirmation before the restaurant can accept it.");
        }

        if (order.getStatus() == OrderStatus.ACCEPTED && order.getAcceptedAt() != null) {
            long prepMins = Duration.between(order.getAcceptedAt(), now).toMinutes();
            if (prepMins >= 15) {
                return Map.of("category", DelayCategory.RESTAURANT_PREPARATION_DELAY.name(),
                        "explanation", "Restaurant has been preparing the order for " + prepMins + " minutes.");
            }
        }

        if (order.getStatus() == OrderStatus.READY && order.getAssignedRiderId() == null) {
            List<DispatchEvent> events = dispatchEventRepository.findTop50ByOrderIdOrderByCreatedAtDesc(orderId);
            boolean exhausted = events.stream().anyMatch(e -> "EXHAUSTED".equals(e.getStatus()));
            if (exhausted) {
                return Map.of("category", DelayCategory.RIDER_UNAVAILABLE.name(),
                        "explanation", "No nearby online rider with remaining capacity is currently available.");
            }
            List<DeliveryOffer> offers = offerRepository.findByOrderId(orderId);
            boolean hasExpiredOrPending = offers.stream().anyMatch(o -> o.getStatus() == OfferStatus.EXPIRED || o.getStatus() == OfferStatus.PENDING);
            if (hasExpiredOrPending) {
                return Map.of("category", DelayCategory.RIDER_ASSIGNMENT_DELAY.name(),
                        "explanation", "Delivery offers are actively awaiting rider acceptance or rotating after timeout.");
            }
            return Map.of("category", DelayCategory.RIDER_ASSIGNMENT_DELAY.name(),
                    "explanation", "Order is ready and waiting in the dispatch queue for rider assignment.");
        }

        if (order.getAssignedRiderId() != null && !order.getStatus().isTerminal()) {
            Optional<RiderGeoPoint> ptOpt = locationStore.getLocation(order.getAssignedRiderId());
            if (ptOpt.isEmpty() || Duration.between(ptOpt.get().lastSeenAt(), now).getSeconds() > 60) {
                return Map.of("category", DelayCategory.LOCATION_UPDATE_MISSING.name(),
                        "explanation", "No recent GPS ping has been received from the assigned rider in the last 60 seconds.");
            }
            if (order.getStatus() == OrderStatus.PICKED_UP && order.getPickedUpAt() != null
                    && Duration.between(order.getPickedUpAt(), now).toMinutes() >= 25) {
                return Map.of("category", DelayCategory.DELIVERY_DELAY.name(),
                        "explanation", "Order has been in transit longer than 25 minutes.");
            }
        }

        return Map.of("category", DelayCategory.UNKNOWN.name(),
                "explanation", "No active delay signal detected from current database records.");
    }
}

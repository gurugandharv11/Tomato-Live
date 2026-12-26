package com.tomato.live.order.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.common.exception.ApiException;
import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.dispatch.entity.DeliveryAssignment;
import com.tomato.live.dispatch.entity.DeliveryOffer;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DeliveryAssignmentRepository;
import com.tomato.live.dispatch.repository.DeliveryOfferRepository;
import com.tomato.live.dispatch.service.DispatchStreamPublisher;
import com.tomato.live.order.dto.CreateOrderRequest;
import com.tomato.live.order.dto.OrderResponse;
import com.tomato.live.order.dto.UpdateOrderStatusRequest;
import com.tomato.live.order.entity.*;
import com.tomato.live.order.repository.IdempotencyRecordRepository;
import com.tomato.live.order.repository.OrderItemRepository;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.order.repository.OrderStatusHistoryRepository;
import com.tomato.live.payment.entity.Payment;
import com.tomato.live.payment.repository.PaymentRepository;
import com.tomato.live.restaurant.entity.MenuItem;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.MenuItemRepository;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.rider.repository.RiderRepository;
import com.tomato.live.security.UserPrincipal;
import com.tomato.live.tracking.dto.TrackingEvent;
import com.tomato.live.tracking.service.EtaService;
import com.tomato.live.tracking.service.TrackingEventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final IdempotencyRecordRepository idempotencyRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final MenuItemRepository menuItemRepository;
    private final PaymentRepository paymentRepository;
    private final DeliveryAssignmentRepository assignmentRepository;
    private final DeliveryOfferRepository offerRepository;
    private final RiderRepository riderRepository;
    private final DispatchStreamPublisher dispatchStreamPublisher;
    private final EtaService etaService;
    private final TrackingEventBus trackingEventBus;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate txTemplate;
    private final TransactionTemplate readOnlyTxTemplate;

    public OrderService(OrderRepository orderRepository,
                        OrderItemRepository orderItemRepository,
                        IdempotencyRecordRepository idempotencyRepository,
                        OrderStatusHistoryRepository historyRepository,
                        CustomerRepository customerRepository,
                        RestaurantRepository restaurantRepository,
                        MenuItemRepository menuItemRepository,
                        PaymentRepository paymentRepository,
                        DeliveryAssignmentRepository assignmentRepository,
                        DeliveryOfferRepository offerRepository,
                        RiderRepository riderRepository,
                        DispatchStreamPublisher dispatchStreamPublisher,
                        EtaService etaService,
                        TrackingEventBus trackingEventBus,
                        ObjectMapper objectMapper,
                        PlatformTransactionManager transactionManager) {
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.idempotencyRepository = idempotencyRepository;
        this.historyRepository = historyRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.menuItemRepository = menuItemRepository;
        this.paymentRepository = paymentRepository;
        this.assignmentRepository = assignmentRepository;
        this.offerRepository = offerRepository;
        this.riderRepository = riderRepository;
        this.dispatchStreamPublisher = dispatchStreamPublisher;
        this.etaService = etaService;
        this.trackingEventBus = trackingEventBus;
        this.objectMapper = objectMapper;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.readOnlyTxTemplate = new TransactionTemplate(transactionManager);
        this.readOnlyTxTemplate.setReadOnly(true);
    }

    /**
     * Non-transactional outer boundary ensures PostgreSQL never reuses an aborted
     * transaction if two concurrent requests hit the UNIQUE (customer_id, idempotency_key) constraint.
     */
    public OrderResponse createOrder(CreateOrderRequest request, String idempotencyKey, UserPrincipal principal) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw ApiException.badRequest("MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }
        String cleanKey = idempotencyKey.trim();
        if (cleanKey.length() > 160) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key exceeds maximum length of 160");
        }

        Customer customer = readOnlyTxTemplate.execute(s ->
                customerRepository.findByUserId(principal.userId())
                        .orElseThrow(() -> ApiException.forbidden("CUSTOMER_REQUIRED", "Only registered customers can place orders")));
        String requestHash = computeRequestHash(request);

        // Fast idempotency check in a clean read transaction
        OrderResponse replay = resolveExistingIdempotency(customer.getId(), cleanKey, requestHash);
        if (replay != null) {
            return replay;
        }

        try {
            return txTemplate.execute(status -> createOrderInTransaction(request, cleanKey, requestHash, customer, principal));
        } catch (DataIntegrityViolationException ex) {
            // Concurrent duplicate rolled back cleanly; read winner in a FRESH transaction
            OrderResponse winner = resolveExistingIdempotency(customer.getId(), cleanKey, requestHash);
            if (winner != null) {
                return winner;
            }
            return readOnlyTxTemplate.execute(s -> orderRepository.findByCustomerIdAndIdempotencyKey(customer.getId(), cleanKey)
                    .map(this::toResponse)
                    .orElseThrow(() -> ex));
        }
    }

    private OrderResponse resolveExistingIdempotency(UUID customerId, String cleanKey, String requestHash) {
        return readOnlyTxTemplate.execute(status -> {
            Optional<IdempotencyRecord> existingRecord = idempotencyRepository
                    .findByCustomerIdAndIdempotencyKey(customerId, cleanKey);
            if (existingRecord.isEmpty()) {
                return null;
            }
            IdempotencyRecord record = existingRecord.get();
            if (record.getRequestHash() != null && !record.getRequestHash().equals(requestHash)) {
                throw ApiException.conflict(
                        "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH",
                        "Idempotency-Key was already used with a different order payload"
                );
            }
            return deserializeOrBuildResponse(record);
        });
    }

    private OrderResponse createOrderInTransaction(CreateOrderRequest request,
                                                   String cleanKey,
                                                   String requestHash,
                                                   Customer customer,
                                                   UserPrincipal principal) {
        Restaurant restaurant = restaurantRepository.findById(request.restaurantId())
                .orElseThrow(() -> ApiException.notFound("RESTAURANT_NOT_FOUND", "Restaurant not found"));
        if (!restaurant.isOpen()) {
            throw ApiException.conflict("RESTAURANT_CLOSED", "Restaurant is currently closed");
        }

        // Server-side item validation & total calculation (NEVER trust client total)
        UUID orderId = UUID.randomUUID();
        BigDecimal total = BigDecimal.ZERO;
        List<OrderItem> orderItems = new ArrayList<>();

        for (CreateOrderRequest.OrderItemRequest reqItem : request.items()) {
            MenuItem menuItem = resolveMenuItem(restaurant.getId(), reqItem);
            if (!menuItem.isAvailable()) {
                throw ApiException.conflict("ITEM_UNAVAILABLE", "Menu item is unavailable: " + menuItem.getName());
            }
            BigDecimal unitPrice = menuItem.getPrice().setScale(2, RoundingMode.HALF_UP);
            OrderItem item = new OrderItem(UUID.randomUUID(), orderId, menuItem.getId(), menuItem.getName(), unitPrice, reqItem.quantity());
            orderItems.add(item);
            total = total.add(item.getLineTotal());
        }
        total = total.setScale(2, RoundingMode.HALF_UP);

        String deliveryAddress = request.deliveryAddress() != null && !request.deliveryAddress().isBlank()
                ? request.deliveryAddress()
                : customer.getDefaultAddress();
        Double deliveryLat = request.deliveryLat() != null ? request.deliveryLat() : customer.getLat();
        Double deliveryLng = request.deliveryLng() != null ? request.deliveryLng() : customer.getLng();

        Order order = new Order(orderId, customer.getId(), restaurant.getId(), total,
                deliveryAddress, deliveryLat, deliveryLng, cleanKey, request.notes());
        orderRepository.saveAndFlush(order);

        orderItemRepository.saveAll(orderItems);
        paymentRepository.save(new Payment(UUID.randomUUID(), orderId, total, PaymentStatus.PENDING));
        historyRepository.save(new OrderStatusHistory(
                UUID.randomUUID(), orderId, null, OrderStatus.PLACED.name(),
                principal.userId(), principal.role().name(), "Order placed"));

        OrderResponse response = toResponse(order, orderItems);
        try {
            String json = objectMapper.writeValueAsString(response);
            idempotencyRepository.saveAndFlush(new IdempotencyRecord(
                    UUID.randomUUID(), customer.getId(), cleanKey, orderId, json, requestHash));
        } catch (DataIntegrityViolationException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Could not serialize idempotency record for order {}", orderId, ex);
        }

        log.info("Order {} placed by customer {} for restaurant {} total={}", orderId, customer.getId(), restaurant.getId(), total);
        return response;
    }

    private String computeRequestHash(CreateOrderRequest request) {
        StringBuilder sb = new StringBuilder();
        sb.append(request.restaurantId()).append('|');
        request.items().stream()
                .sorted(Comparator.comparing(i -> (i.menuItemId() != null ? i.menuItemId().toString() : "")
                        + "|" + (i.name() != null ? i.name().trim().toLowerCase() : "")))
                .forEach(i -> sb.append(i.menuItemId() != null ? i.menuItemId() : "")
                        .append(':')
                        .append(i.name() != null ? i.name().trim().toLowerCase() : "")
                        .append(':')
                        .append(i.quantity())
                        .append(';'));
        sb.append('|').append(request.deliveryAddress() != null ? request.deliveryAddress().trim() : "")
                .append('|').append(request.deliveryLat() != null ? request.deliveryLat() : "")
                .append('|').append(request.deliveryLng() != null ? request.deliveryLng() : "")
                .append('|').append(request.notes() != null ? request.notes().trim() : "");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(sb.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    @Transactional
    public OrderResponse updateStatus(UUID orderId, UpdateOrderStatusRequest request, UserPrincipal principal) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));

        OrderStatus current = order.getStatus();
        OrderStatus next = request.status();

        enforceStatusChangeAuthorization(order, next, principal);

        if (current == next) {
            throw ApiException.conflict("INVALID_STATE_TRANSITION", "Order is already in status " + current);
        }
        if (!current.canTransitionTo(next)) {
            throw ApiException.conflict("INVALID_STATE_TRANSITION",
                    "Illegal transition from " + current + " to " + next);
        }

        // Strict payment verification gate before restaurant acceptance
        if (next == OrderStatus.ACCEPTED && order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
            throw ApiException.conflict("PAYMENT_NOT_VERIFIED",
                    "Order cannot transition to ACCEPTED until payment is verified via signed webhook");
        }

        Instant now = Instant.now();
        order.transitionTo(next, now);
        orderRepository.saveAndFlush(order);

        historyRepository.save(new OrderStatusHistory(
                UUID.randomUUID(), orderId, current.name(), next.name(),
                principal.userId(), principal.role().name(), request.reason()));

        if (next == OrderStatus.DELIVERED || next == OrderStatus.CANCELLED) {
            completeAssignmentAndReleaseRider(order, next == OrderStatus.DELIVERED ? "COMPLETED" : "CANCELLED", now);
        }

        TrackingEvent trackingSnapshot = etaService.buildSnapshot(order);
        afterCommit(() -> {
            if (next == OrderStatus.READY) {
                dispatchStreamPublisher.publishOrderReady(order.getId(), UUID.randomUUID());
            }
            trackingEventBus.publish(trackingSnapshot);
        });

        log.info("Order {} transitioned {} -> {} by {} ({})", orderId, current, next, principal.role(), principal.userId());
        return toResponse(order);
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(UUID orderId, UserPrincipal principal) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));
        enforceReadAuthorization(order, principal);
        return toResponse(order);
    }

    @Transactional(readOnly = true)
    public List<OrderResponse> listMyOrders(UserPrincipal principal) {
        List<Order> orders = switch (principal.role()) {
            case ADMIN -> orderRepository.findAll();
            case CUSTOMER -> customerRepository.findByUserId(principal.userId())
                    .map(c -> orderRepository.findByCustomerIdOrderByCreatedAtDesc(c.getId()))
                    .orElse(List.of());
            case RESTAURANT -> restaurantRepository.findByUserId(principal.userId())
                    .map(r -> orderRepository.findByRestaurantIdOrderByCreatedAtDesc(r.getId()))
                    .orElse(List.of());
            case RIDER -> riderRepository.findByUserId(principal.userId())
                    .map(ri -> orderRepository.findByAssignedRiderIdOrderByCreatedAtDesc(ri.getId()))
                    .orElse(List.of());
        };
        return orders.stream().map(this::toResponse).toList();
    }

    public void enforceReadAuthorization(Order order, UserPrincipal principal) {
        if (principal.role() == Role.ADMIN) return;
        boolean allowed = switch (principal.role()) {
            case CUSTOMER -> customerRepository.findByUserId(principal.userId())
                    .map(c -> c.getId().equals(order.getCustomerId())).orElse(false);
            case RESTAURANT -> restaurantRepository.findByUserId(principal.userId())
                    .map(r -> r.getId().equals(order.getRestaurantId())).orElse(false);
            case RIDER -> riderRepository.findByUserId(principal.userId())
                    .map(ri -> ri.getId().equals(order.getAssignedRiderId())).orElse(false);
            default -> false;
        };
        if (!allowed) {
            throw ApiException.forbidden("ORDER_ACCESS_DENIED", "You are not authorized to access this order");
        }
    }

    private void enforceStatusChangeAuthorization(Order order, OrderStatus next, UserPrincipal principal) {
        if (principal.role() == Role.ADMIN) return;

        switch (next) {
            case ACCEPTED, READY -> {
                boolean ownsRestaurant = principal.role() == Role.RESTAURANT && restaurantRepository.findByUserId(principal.userId())
                        .map(r -> r.getId().equals(order.getRestaurantId())).orElse(false);
                if (!ownsRestaurant) {
                    throw ApiException.forbidden("FORBIDDEN", "Only the owning restaurant or admin can transition order to " + next);
                }
            }
            case PICKED_UP, DELIVERED -> {
                boolean ownsRider = principal.role() == Role.RIDER && riderRepository.findByUserId(principal.userId())
                        .map(ri -> ri.getId().equals(order.getAssignedRiderId())).orElse(false);
                if (!ownsRider) {
                    throw ApiException.forbidden("FORBIDDEN", "Only the assigned rider or admin can transition order to " + next);
                }
            }
            case CANCELLED -> {
                boolean ownsCustomer = principal.role() == Role.CUSTOMER && customerRepository.findByUserId(principal.userId())
                        .map(c -> c.getId().equals(order.getCustomerId())).orElse(false);
                boolean ownsRestaurant = principal.role() == Role.RESTAURANT && restaurantRepository.findByUserId(principal.userId())
                        .map(r -> r.getId().equals(order.getRestaurantId())).orElse(false);
                if (!ownsCustomer && !ownsRestaurant) {
                    throw ApiException.forbidden("FORBIDDEN", "Only the customer, owning restaurant, or admin can cancel this order");
                }
            }
            default -> throw ApiException.badRequest("INVALID_STATUS", "Unsupported status target: " + next);
        }
    }

    private void completeAssignmentAndReleaseRider(Order order, String assignmentStatus, Instant now) {
        Optional<DeliveryAssignment> assignmentOpt = assignmentRepository.findByOrderId(order.getId());
        if (assignmentOpt.isPresent()) {
            DeliveryAssignment assignment = assignmentOpt.get();
            if ("ACTIVE".equals(assignment.getStatus())) {
                assignment.markCompleted(assignmentStatus, now);
                assignmentRepository.save(assignment);
                riderRepository.releaseCapacity(assignment.getRiderId(), now);
            }
        }
        if ("CANCELLED".equals(assignmentStatus)) {
            offerRepository.findByOrderId(order.getId()).stream()
                    .filter(o -> o.getStatus() == OfferStatus.PENDING)
                    .forEach(o -> {
                        o.setStatus(OfferStatus.CANCELLED, now);
                        offerRepository.save(o);
                    });
        }
    }

    private MenuItem resolveMenuItem(UUID restaurantId, CreateOrderRequest.OrderItemRequest reqItem) {
        if (reqItem.menuItemId() != null) {
            return menuItemRepository.findByIdAndRestaurantId(reqItem.menuItemId(), restaurantId)
                    .orElseThrow(() -> ApiException.badRequest("INVALID_MENU_ITEM",
                            "Menu item does not belong to the specified restaurant"));
        }
        if (reqItem.name() != null && !reqItem.name().isBlank()) {
            return menuItemRepository.findFirstByRestaurantIdAndNameIgnoreCase(restaurantId, reqItem.name().trim())
                    .orElseThrow(() -> ApiException.badRequest("INVALID_MENU_ITEM",
                            "Menu item not found: " + reqItem.name()));
        }
        throw ApiException.badRequest("INVALID_MENU_ITEM", "Each item must specify menuItemId or name");
    }

    private OrderResponse deserializeOrBuildResponse(IdempotencyRecord record) {
        try {
            return objectMapper.readValue(record.getResponseBody(), OrderResponse.class);
        } catch (Exception ex) {
            return orderRepository.findById(record.getOrderId())
                    .map(this::toResponse)
                    .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Original order not found"));
        }
    }

    public OrderResponse toResponse(Order order) {
        return toResponse(order, orderItemRepository.findByOrderId(order.getId()));
    }

    private OrderResponse toResponse(Order order, List<OrderItem> items) {
        List<OrderResponse.OrderItemView> views = items.stream()
                .map(i -> new OrderResponse.OrderItemView(
                        i.getMenuItemId() != null ? i.getMenuItemId().toString() : null,
                        i.getItemName(), i.getUnitPrice(), i.getQuantity(), i.getLineTotal()))
                .toList();
        return new OrderResponse(
                order.getId().toString(),
                order.getStatus().name(),
                order.getTotal(),
                order.getPaymentStatus().name(),
                order.getCustomerId().toString(),
                order.getRestaurantId().toString(),
                order.getAssignedRiderId() != null ? order.getAssignedRiderId().toString() : null,
                order.getDeliveryAddress(),
                order.getDeliveryLat(),
                order.getDeliveryLng(),
                order.getPlacedAt(),
                order.getAcceptedAt(),
                order.getReadyAt(),
                order.getPickedUpAt(),
                order.getDeliveredAt(),
                views
        );
    }

    private void afterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        task.run();
                    } catch (Exception ex) {
                        log.error("Post-commit hook failed", ex);
                    }
                }
            });
        } else {
            task.run();
        }
    }
}

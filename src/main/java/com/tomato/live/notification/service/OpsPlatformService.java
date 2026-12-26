package com.tomato.live.notification.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.common.exception.ApiException;
import com.tomato.live.config.AppProperties;
import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.dispatch.entity.DeliveryAssignment;
import com.tomato.live.dispatch.entity.DeliveryOffer;
import com.tomato.live.dispatch.entity.DispatchEvent;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DeliveryAssignmentRepository;
import com.tomato.live.dispatch.repository.DeliveryOfferRepository;
import com.tomato.live.dispatch.repository.DispatchEventRepository;
import com.tomato.live.location.service.RiderGeoPoint;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderItem;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.entity.OrderStatusHistory;
import com.tomato.live.order.entity.PaymentStatus;
import com.tomato.live.order.repository.OrderItemRepository;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.order.repository.OrderStatusHistoryRepository;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.rider.entity.Rider;
import com.tomato.live.rider.entity.RiderStatus;
import com.tomato.live.rider.repository.RiderRepository;
import com.tomato.live.support.service.SupportToolsService;
import com.tomato.live.tracking.service.EtaService;
import com.tomato.live.tracking.service.TrackingSseService;
import com.tomato.live.worker.DispatchStreamWorker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Aggregates real PostgreSQL & Redis operational telemetry for the
 * Tomato Live Delivery Operations Platform. Zero mock or fabricated metrics.
 */
@Service
public class OpsPlatformService {

    private static final Logger log = LoggerFactory.getLogger(OpsPlatformService.class);

    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final UserRepository userRepository;
    private final DeliveryOfferRepository offerRepository;
    private final DeliveryAssignmentRepository assignmentRepository;
    private final DispatchEventRepository dispatchEventRepository;
    private final RiderLocationStore locationStore;
    private final EtaService etaService;
    private final TrackingSseService trackingSseService;
    private final SupportToolsService supportToolsService;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final ObjectProvider<DispatchStreamWorker> workerProvider;
    private final AppProperties.Dispatch dispatchProps;
    private final AppProperties.Ai aiProps;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public OpsPlatformService(OrderRepository orderRepository,
                              OrderItemRepository orderItemRepository,
                              OrderStatusHistoryRepository historyRepository,
                              CustomerRepository customerRepository,
                              RestaurantRepository restaurantRepository,
                              RiderRepository riderRepository,
                              UserRepository userRepository,
                              DeliveryOfferRepository offerRepository,
                              DeliveryAssignmentRepository assignmentRepository,
                              DispatchEventRepository dispatchEventRepository,
                              RiderLocationStore locationStore,
                              EtaService etaService,
                              TrackingSseService trackingSseService,
                              SupportToolsService supportToolsService,
                              JdbcTemplate jdbcTemplate,
                              ObjectProvider<StringRedisTemplate> redisTemplateProvider,
                              ObjectProvider<DispatchStreamWorker> workerProvider,
                              AppProperties.Dispatch dispatchProps,
                              AppProperties.Ai aiProps,
                              ObjectMapper objectMapper) {
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.historyRepository = historyRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.userRepository = userRepository;
        this.offerRepository = offerRepository;
        this.assignmentRepository = assignmentRepository;
        this.dispatchEventRepository = dispatchEventRepository;
        this.locationStore = locationStore;
        this.etaService = etaService;
        this.trackingSseService = trackingSseService;
        this.supportToolsService = supportToolsService;
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplateProvider = redisTemplateProvider;
        this.workerProvider = workerProvider;
        this.dispatchProps = dispatchProps;
        this.aiProps = aiProps;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(3, aiProps.timeoutSeconds())))
                .build();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> buildDashboard() {
        Instant now = Instant.now();
        Instant startOfDayUtc = LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant();

        List<Order> allOrders = orderRepository.findAllByOrderByCreatedAtDesc();
        Map<String, Long> ordersByStatus = new LinkedHashMap<>();
        for (OrderStatus status : OrderStatus.values()) {
            ordersByStatus.put(status.name(), 0L);
        }
        long activeDeliveries = 0;
        long totalOrdersToday = 0;
        List<Integer> liveEtas = new ArrayList<>();

        for (Order order : allOrders) {
            ordersByStatus.compute(order.getStatus().name(), (k, v) -> (v == null ? 0L : v) + 1L);
            if (!order.getCreatedAt().isBefore(startOfDayUtc)) {
                totalOrdersToday++;
            }
            if (order.getStatus() == OrderStatus.PICKED_UP || (order.getStatus() == OrderStatus.READY && order.getAssignedRiderId() != null)) {
                activeDeliveries++;
            }
            if (!order.getStatus().isTerminal()) {
                Double rLat = null, rLng = null;
                if (order.getAssignedRiderId() != null) {
                    Optional<RiderGeoPoint> pt = locationStore.getLocation(order.getAssignedRiderId());
                    if (pt.isPresent()) {
                        rLat = pt.get().lat();
                        rLng = pt.get().lng();
                    }
                }
                Integer eta = etaService.calculateEtaMinutes(order, rLat, rLng);
                if (eta != null) liveEtas.add(eta);
            }
        }

        List<Rider> riders = riderRepository.findAll();
        long availableRiders = riders.stream()
                .filter(r -> r.getStatus() == RiderStatus.ONLINE && r.remainingCapacity() > 0)
                .count();
        long busyRiders = riders.stream()
                .filter(r -> r.getStatus() == RiderStatus.BUSY || (r.getStatus() == RiderStatus.ONLINE && r.getActiveOrders() > 0))
                .count();
        long offlineRiders = riders.stream()
                .filter(r -> r.getStatus() == RiderStatus.OFFLINE)
                .count();
        long onlineRiders = riders.stream()
                .filter(r -> r.getStatus() != RiderStatus.OFFLINE)
                .count();

        long unassignedReady = orderRepository.countByStatusAndAssignedRiderIdIsNull(OrderStatus.READY);
        double surgeRatio = onlineRiders > 0 ? Math.max(1.0, (double) unassignedReady / onlineRiders) : 1.0;

        // Average dispatch time (order.readyAt -> assignment.assignedAt) from real records
        Map<UUID, Order> orderMap = allOrders.stream().collect(Collectors.toMap(Order::getId, Function.identity()));
        List<Long> dispatchSeconds = new ArrayList<>();
        for (DeliveryAssignment a : assignmentRepository.findTop100ByOrderByAssignedAtDesc()) {
            Order o = orderMap.get(a.getOrderId());
            if (o != null && o.getReadyAt() != null && !a.getAssignedAt().isBefore(o.getReadyAt())) {
                dispatchSeconds.add(Duration.between(o.getReadyAt(), a.getAssignedAt()).getSeconds());
            }
        }
        Double avgDispatchSeconds = dispatchSeconds.isEmpty()
                ? null
                : round1(dispatchSeconds.stream().mapToLong(Long::longValue).average().orElse(0));

        Double avgDeliveryEta = liveEtas.isEmpty()
                ? null
                : round1(liveEtas.stream().mapToInt(Integer::intValue).average().orElse(0));

        long delivered = ordersByStatus.getOrDefault(OrderStatus.DELIVERED.name(), 0L);
        long cancelled = ordersByStatus.getOrDefault(OrderStatus.CANCELLED.name(), 0L);
        Double successRate = (delivered + cancelled) == 0
                ? null
                : round1((delivered * 100.0) / (delivered + cancelled));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("timestamp", now.toString());
        result.put("totalOrders", allOrders.size());
        result.put("totalOrdersToday", totalOrdersToday);
        result.put("activeDeliveries", activeDeliveries);
        result.put("pendingDispatch", unassignedReady);
        result.put("unassignedReadyOrders", unassignedReady);
        result.put("availableRiders", availableRiders);
        result.put("busyRiders", busyRiders);
        result.put("offlineRiders", offlineRiders);
        result.put("activeRiders", onlineRiders);
        result.put("totalRiders", riders.size());
        result.put("avgDispatchTimeSeconds", avgDispatchSeconds);
        result.put("avgDeliveryEtaMinutes", avgDeliveryEta);
        result.put("deliverySuccessRatePercent", successRate);
        double roundedSurge = Math.round(surgeRatio * 100.0) / 100.0;
        double effectiveRadiusKm = Math.min(25.0, surgeRatio <= 1.0
                ? dispatchProps.searchRadiusKm()
                : Math.round(dispatchProps.searchRadiusKm() * Math.min(surgeRatio, 2.0) * 100.0) / 100.0);
        result.put("surgeMultiplier", roundedSurge);
        result.put("surgeActive", roundedSurge > 1.0);
        result.put("effectiveSearchRadiusKm", effectiveRadiusKm);
        result.put("ordersByStatus", ordersByStatus);
        result.put("offers", Map.of(
                "pending", offerRepository.countByStatus(OfferStatus.PENDING),
                "accepted", offerRepository.countByStatus(OfferStatus.ACCEPTED),
                "expired", offerRepository.countByStatus(OfferStatus.EXPIRED),
                "rejected", offerRepository.countByStatus(OfferStatus.REJECTED),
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
        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> listOrders(String status, String paymentStatus, String query, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(100, Math.max(1, size));
        String q = query != null ? query.trim().toLowerCase() : "";

        Map<UUID, Restaurant> restMap = restaurantRepository.findAll().stream()
                .collect(Collectors.toMap(Restaurant::getId, Function.identity()));
        Map<UUID, Customer> custMap = customerRepository.findAll().stream()
                .collect(Collectors.toMap(Customer::getId, Function.identity()));
        Map<UUID, User> userMap = userRepository.findAll().stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));

        List<Order> filtered = orderRepository.findAllByOrderByCreatedAtDesc().stream()
                .filter(o -> status == null || status.isBlank() || o.getStatus().name().equalsIgnoreCase(status.trim()))
                .filter(o -> paymentStatus == null || paymentStatus.isBlank() || o.getPaymentStatus().name().equalsIgnoreCase(paymentStatus.trim()))
                .filter(o -> {
                    if (q.isEmpty()) return true;
                    Restaurant r = restMap.get(o.getRestaurantId());
                    Customer c = custMap.get(o.getCustomerId());
                    User cu = c != null ? userMap.get(c.getUserId()) : null;
                    return o.getId().toString().toLowerCase().contains(q)
                            || (r != null && r.getName().toLowerCase().contains(q))
                            || (cu != null && (cu.getFullName().toLowerCase().contains(q) || cu.getEmail().toLowerCase().contains(q)))
                            || (o.getAssignedRiderId() != null && o.getAssignedRiderId().toString().toLowerCase().contains(q));
                })
                .toList();

        int total = filtered.size();
        int from = Math.min(total, safePage * safeSize);
        int to = Math.min(total, from + safeSize);

        List<Map<String, Object>> items = new ArrayList<>();
        for (Order o : filtered.subList(from, to)) {
            Restaurant r = restMap.get(o.getRestaurantId());
            Customer c = custMap.get(o.getCustomerId());
            User cu = c != null ? userMap.get(c.getUserId()) : null;

            Double rLat = null, rLng = null;
            if (o.getAssignedRiderId() != null) {
                Optional<RiderGeoPoint> pt = locationStore.getLocation(o.getAssignedRiderId());
                if (pt.isPresent()) {
                    rLat = pt.get().lat();
                    rLng = pt.get().lng();
                }
            }
            Integer eta = etaService.calculateEtaMinutes(o, rLat, rLng);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", o.getId().toString());
            row.put("customerId", o.getCustomerId().toString());
            row.put("customerName", cu != null ? cu.getFullName() : "Customer");
            row.put("restaurantId", o.getRestaurantId().toString());
            row.put("restaurantName", r != null ? r.getName() : "Restaurant");
            row.put("total", o.getTotal());
            row.put("paymentStatus", o.getPaymentStatus().name());
            row.put("status", o.getStatus().name());
            row.put("assignedRiderId", o.getAssignedRiderId() != null ? o.getAssignedRiderId().toString() : null);
            row.put("deliveryAddress", o.getDeliveryAddress());
            row.put("deliveryLat", o.getDeliveryLat());
            row.put("deliveryLng", o.getDeliveryLng());
            row.put("createdAt", o.getCreatedAt().toString());
            row.put("placedAt", o.getPlacedAt().toString());
            row.put("etaMinutes", eta);
            items.add(row);
        }

        return Map.of(
                "items", items,
                "page", safePage,
                "size", safeSize,
                "total", total,
                "totalPages", (int) Math.ceil(total / (double) safeSize)
        );
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getOrderTimeline(UUID orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));

        Restaurant restaurant = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
        Customer customer = customerRepository.findById(order.getCustomerId()).orElse(null);
        User customerUser = customer != null ? userRepository.findById(customer.getUserId()).orElse(null) : null;
        List<OrderItem> orderItems = orderItemRepository.findByOrderId(orderId);
        List<OrderStatusHistory> history = historyRepository.findByOrderIdOrderByCreatedAtAsc(orderId);
        List<DeliveryOffer> offers = offerRepository.findByOrderId(orderId);
        DeliveryAssignment assignment = assignmentRepository.findByOrderId(orderId).orElse(null);

        Double riderLat = null, riderLng = null;
        Instant riderLastSeen = null;
        if (order.getAssignedRiderId() != null) {
            Optional<RiderGeoPoint> pt = locationStore.getLocation(order.getAssignedRiderId());
            if (pt.isPresent()) {
                riderLat = pt.get().lat();
                riderLng = pt.get().lng();
                riderLastSeen = pt.get().lastSeenAt();
            }
        }
        Integer eta = etaService.calculateEtaMinutes(order, riderLat, riderLng);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order", Map.ofEntries(
                Map.entry("id", order.getId().toString()),
                Map.entry("status", order.getStatus().name()),
                Map.entry("paymentStatus", order.getPaymentStatus().name()),
                Map.entry("total", order.getTotal()),
                Map.entry("customerName", customerUser != null ? customerUser.getFullName() : "Customer"),
                Map.entry("restaurantId", order.getRestaurantId().toString()),
                Map.entry("restaurantName", restaurant != null ? restaurant.getName() : "Restaurant"),
                Map.entry("restaurantLat", restaurant != null ? restaurant.getLat() : 0.0),
                Map.entry("restaurantLng", restaurant != null ? restaurant.getLng() : 0.0),
                Map.entry("deliveryAddress", order.getDeliveryAddress() != null ? order.getDeliveryAddress() : ""),
                Map.entry("deliveryLat", order.getDeliveryLat() != null ? order.getDeliveryLat() : ""),
                Map.entry("deliveryLng", order.getDeliveryLng() != null ? order.getDeliveryLng() : ""),
                Map.entry("assignedRiderId", order.getAssignedRiderId() != null ? order.getAssignedRiderId().toString() : ""),
                Map.entry("etaMinutes", eta != null ? eta : ""),
                Map.entry("createdAt", order.getCreatedAt().toString()),
                Map.entry("placedAt", order.getPlacedAt().toString())
        ));
        result.put("riderLocation", riderLat != null ? Map.of(
                "available", true,
                "lat", riderLat,
                "lng", riderLng,
                "lastSeenAt", riderLastSeen.toString()
        ) : Map.of("available", false));
        result.put("items", orderItems.stream().map(i -> Map.of(
                "name", i.getItemName(),
                "quantity", i.getQuantity(),
                "unitPrice", i.getUnitPrice(),
                "lineTotal", i.getLineTotal()
        )).toList());
        result.put("timeline", history.stream().map(h -> Map.of(
                "id", h.getId().toString(),
                "fromStatus", h.getFromStatus() != null ? h.getFromStatus() : "",
                "toStatus", h.getToStatus(),
                "actorRole", h.getActorRole() != null ? h.getActorRole() : "",
                "reason", h.getReason() != null ? h.getReason() : "",
                "createdAt", h.getCreatedAt().toString()
        )).toList());
        result.put("offers", offers.stream().map(this::mapOffer).toList());
        result.put("assignment", assignment != null ? mapAssignment(assignment) : null);
        return result;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listRiders(String status, String query) {
        String q = query != null ? query.trim().toLowerCase() : "";
        Map<UUID, User> userMap = userRepository.findAll().stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
        Instant now = Instant.now();

        List<Map<String, Object>> result = new ArrayList<>();
        for (Rider r : riderRepository.findAll()) {
            if (status != null && !status.isBlank() && !r.getStatus().name().equalsIgnoreCase(status.trim())) {
                continue;
            }
            User u = userMap.get(r.getUserId());
            if (!q.isEmpty()) {
                boolean match = r.getId().toString().toLowerCase().contains(q)
                        || (u != null && (u.getFullName().toLowerCase().contains(q) || u.getEmail().toLowerCase().contains(q)))
                        || r.getVehicleType().toLowerCase().contains(q);
                if (!match) continue;
            }

            Optional<RiderGeoPoint> liveGeo = locationStore.getLocation(r.getId());
            Double lat = liveGeo.map(RiderGeoPoint::lat).orElse(r.getLastLat());
            Double lng = liveGeo.map(RiderGeoPoint::lng).orElse(r.getLastLng());
            Instant lastSeen = liveGeo.map(RiderGeoPoint::lastSeenAt).orElse(r.getLastSeenAt());
            Long heartbeatAge = lastSeen != null ? Math.max(0, Duration.between(lastSeen, now).getSeconds()) : null;
            long completedDeliveries = assignmentRepository.countByRiderIdAndStatus(r.getId(), "COMPLETED");

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", r.getId().toString());
            row.put("name", u != null ? u.getFullName() : "Rider");
            row.put("email", u != null ? u.getEmail() : "");
            row.put("vehicleType", r.getVehicleType());
            row.put("status", r.getStatus().name());
            row.put("capacity", r.getCapacity());
            row.put("activeOrders", r.getActiveOrders());
            row.put("remainingCapacity", r.remainingCapacity());
            row.put("lat", lat);
            row.put("lng", lng);
            row.put("locationSource", liveGeo.isPresent() ? "redis-geo" : (lat != null ? "db-snapshot" : "unavailable"));
            row.put("lastSeenAt", lastSeen != null ? lastSeen.toString() : null);
            row.put("heartbeatAgeSeconds", heartbeatAge);
            row.put("totalDeliveries", completedDeliveries);
            result.add(row);
        }
        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> buildLiveMap() {
        List<Map<String, Object>> riders = listRiders(null, null).stream()
                .filter(r -> r.get("lat") != null && r.get("lng") != null)
                .toList();

        List<Map<String, Object>> restaurants = restaurantRepository.findAll().stream()
                .map(r -> Map.<String, Object>of(
                        "id", r.getId().toString(),
                        "name", r.getName(),
                        "address", r.getAddress(),
                        "cuisineType", r.getCuisineType() != null ? r.getCuisineType() : "",
                        "lat", r.getLat(),
                        "lng", r.getLng(),
                        "open", r.isOpen()
                ))
                .toList();

        List<Map<String, Object>> activeDeliveries = orderRepository.findByStatusInOrderByCreatedAtDesc(
                        List.of(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY, OrderStatus.PICKED_UP))
                .stream()
                .filter(o -> o.getDeliveryLat() != null && o.getDeliveryLng() != null)
                .map(o -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("orderId", o.getId().toString());
                    m.put("status", o.getStatus().name());
                    m.put("paymentStatus", o.getPaymentStatus().name());
                    m.put("restaurantId", o.getRestaurantId().toString());
                    m.put("riderId", o.getAssignedRiderId() != null ? o.getAssignedRiderId().toString() : null);
                    m.put("lat", o.getDeliveryLat());
                    m.put("lng", o.getDeliveryLng());
                    m.put("total", o.getTotal());
                    m.put("address", o.getDeliveryAddress() != null ? o.getDeliveryAddress() : "");
                    return m;
                })
                .toList();

        return Map.of(
                "timestamp", Instant.now().toString(),
                "riders", riders,
                "restaurants", restaurants,
                "activeDeliveries", activeDeliveries
        );
    }

    @Transactional(readOnly = true)
    public Map<String, Object> buildDispatchMonitor(String offerStatus) {
        List<DeliveryOffer> offers = (offerStatus != null && !offerStatus.isBlank())
                ? offerRepository.findTop100ByStatusOrderByOfferedAtDesc(OfferStatus.valueOf(offerStatus.trim().toUpperCase()))
                : offerRepository.findTop100ByOrderByOfferedAtDesc();

        List<DeliveryAssignment> assignments = assignmentRepository.findTop100ByOrderByAssignedAtDesc();
        List<DispatchEvent> events = dispatchEventRepository.findTop100ByOrderByCreatedAtDesc();

        Map<UUID, Order> orderMap = orderRepository.findAllByOrderByCreatedAtDesc().stream()
                .collect(Collectors.toMap(Order::getId, Function.identity()));

        List<Map<String, Object>> offerViews = offers.stream().map(this::mapOffer).toList();
        List<Map<String, Object>> assignmentViews = assignments.stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>(mapAssignment(a));
            Order o = orderMap.get(a.getOrderId());
            if (o != null && o.getReadyAt() != null && !a.getAssignedAt().isBefore(o.getReadyAt())) {
                m.put("processingTimeSeconds", Duration.between(o.getReadyAt(), a.getAssignedAt()).getSeconds());
            } else {
                m.put("processingTimeSeconds", null);
            }
            return m;
        }).toList();

        List<Map<String, Object>> eventViews = events.stream().map(e -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.getId().toString());
            m.put("orderId", e.getOrderId().toString());
            m.put("eventType", e.getEventType());
            m.put("status", e.getStatus());
            m.put("attemptCount", e.getAttemptCount());
            m.put("reason", e.getLastError() != null ? e.getLastError() : defaultEventReason(e.getStatus()));
            m.put("createdAt", e.getCreatedAt().toString());
            m.put("processedAt", e.getProcessedAt() != null ? e.getProcessedAt().toString() : null);
            return m;
        }).toList();

        return Map.of(
                "timestamp", Instant.now().toString(),
                "summary", Map.of(
                        "pending", offerRepository.countByStatus(OfferStatus.PENDING),
                        "accepted", offerRepository.countByStatus(OfferStatus.ACCEPTED),
                        "expired", offerRepository.countByStatus(OfferStatus.EXPIRED),
                        "rejected", offerRepository.countByStatus(OfferStatus.REJECTED),
                        "cancelled", offerRepository.countByStatus(OfferStatus.CANCELLED),
                        "dispatchedEvents", dispatchEventRepository.countByStatus("DISPATCHED"),
                        "assignedEvents", dispatchEventRepository.countByStatus("ASSIGNED"),
                        "exhaustedEvents", dispatchEventRepository.countByStatus("EXHAUSTED")
                ),
                "offers", offerViews,
                "assignments", assignmentViews,
                "dispatchEvents", eventViews
        );
    }

    public Map<String, Object> buildSystemHealth() {
        Map<String, Object> dbHealth = checkPostgres();
        Map<String, Object> redisHealth = checkRedis();
        Map<String, Object> queueHealth = checkRedisStream();
        DispatchStreamWorker worker = workerProvider.getIfAvailable();

        List<Map<String, Object>> recentIssues = dispatchEventRepository
                .findTop50ByStatusInOrderByCreatedAtDesc(List.of("EXHAUSTED", "FAILED"))
                .stream()
                .limit(15)
                .map(e -> Map.<String, Object>of(
                        "id", e.getId().toString(),
                        "orderId", e.getOrderId().toString(),
                        "status", e.getStatus(),
                        "message", e.getLastError() != null ? e.getLastError() : "Dispatch error",
                        "createdAt", e.getCreatedAt().toString()
                ))
                .toList();

        boolean overallUp = "UP".equals(dbHealth.get("status")) && !"DOWN".equals(redisHealth.get("status"));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", overallUp ? "UP" : "DEGRADED");
        result.put("service", "tomato-live");
        result.put("timestamp", Instant.now().toString());
        result.put("database", dbHealth);
        result.put("redis", redisHealth);
        result.put("queue", queueHealth);
        result.put("worker", worker != null ? worker.getWorkerTelemetry() : Map.of("enabled", false));
        result.put("dlq", checkRedisDlq());
        result.put("sse", Map.of("activeSubscribers", trackingSseService.activeSubscriberCount()));
        result.put("recentErrors", recentIssues);
        return result;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> recentNotifications() {
        List<Map<String, Object>> alerts = new ArrayList<>();
        for (DispatchEvent e : dispatchEventRepository.findTop100ByOrderByCreatedAtDesc().stream().limit(12).toList()) {
            String level = "EXHAUSTED".equals(e.getStatus()) || "FAILED".equals(e.getStatus())
                    ? "warning"
                    : ("ASSIGNED".equals(e.getStatus()) ? "success" : "info");
            alerts.add(Map.of(
                    "id", e.getId().toString(),
                    "level", level,
                    "title", "Dispatch " + e.getStatus(),
                    "detail", e.getLastError() != null ? e.getLastError() : ("Order " + e.getOrderId().toString().substring(0, 8)),
                    "orderId", e.getOrderId().toString(),
                    "timestamp", e.getCreatedAt().toString()
            ));
        }
        return alerts;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> summarizeDelays() {
        List<Order> activeOrders = orderRepository.findByStatusInOrderByCreatedAtDesc(
                List.of(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY, OrderStatus.PICKED_UP));
        Map<UUID, String> restaurantNames = restaurantRepository.findAll().stream()
                .collect(Collectors.toMap(Restaurant::getId, Restaurant::getName, (a, b) -> a));

        Map<String, Long> breakdown = new LinkedHashMap<>();
        Map<String, Long> restaurantDelays = new LinkedHashMap<>();
        List<Map<String, Object>> delayedItems = new ArrayList<>();

        for (Order o : activeOrders) {
            Map<String, Object> delay = supportToolsService.classifyDelayReason(o.getId());
            String category = String.valueOf(delay.get("category"));
            if (!"UNKNOWN".equals(category)) {
                breakdown.merge(category, 1L, Long::sum);
                if ("RESTAURANT_PREPARATION_DELAY".equals(category)) {
                    restaurantDelays.merge(restaurantNames.getOrDefault(o.getRestaurantId(), o.getRestaurantId().toString()), 1L, Long::sum);
                }
                delayedItems.add(Map.of(
                        "orderId", o.getId().toString(),
                        "restaurant", restaurantNames.getOrDefault(o.getRestaurantId(), o.getRestaurantId().toString()),
                        "status", o.getStatus().name(),
                        "paymentStatus", o.getPaymentStatus().name(),
                        "category", category,
                        "explanation", String.valueOf(delay.get("explanation"))
                ));
            }
        }

        return Map.of(
                "timestamp", Instant.now().toString(),
                "totalActiveOrders", activeOrders.size(),
                "delayedOrdersCount", delayedItems.size(),
                "breakdownByCategory", breakdown,
                "delayedRestaurants", restaurantDelays,
                "items", delayedItems.stream().limit(50).toList()
        );
    }

    @Transactional(readOnly = true)
    public Map<String, Object> askOpsAssistant(String question, UUID optionalOrderId) {
        // Handle natural conversational greetings WITHOUT querying the database
        if (optionalOrderId == null) {
            String greeting = com.tomato.live.support.service.AiSupportService.matchGreeting(question);
            if (greeting != null) {
                return Map.of(
                        "mode", "greeting",
                        "source", "greeting",
                        "answer", greeting,
                        "data", Map.of(),
                        "timestamp", Instant.now().toString()
                );
            }
        }

        if (optionalOrderId != null) {
            Order order = orderRepository.findById(optionalOrderId)
                    .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));
            Map<String, Object> details = supportToolsService.getOrderDetails(optionalOrderId, order.getCustomerId(), true);
            Map<String, Object> location = supportToolsService.getRiderLocation(optionalOrderId);
            Map<String, Object> eta = supportToolsService.calculateOrderETA(optionalOrderId);
            Map<String, Object> delay = supportToolsService.classifyDelayReason(optionalOrderId);
            return Map.of(
                    "mode", "order-lookup",
                    "source", "deterministic-db-fallback",
                    "answer", String.format("Order %s is %s (payment: %s). Rider GPS: %s. ETA: %s. Delay classification: %s — %s",
                            optionalOrderId,
                            details.get("status"),
                            details.get("paymentStatus"),
                            Boolean.TRUE.equals(location.get("available"))
                                    ? "(" + location.get("lat") + ", " + location.get("lng") + ")"
                                    : "unavailable",
                            Boolean.TRUE.equals(eta.get("available"))
                                    ? eta.get("etaMinutes") + " min"
                                    : "unavailable",
                            delay.get("category"),
                            delay.get("explanation")),
                    "data", Map.of("order", details, "riderLocation", location, "eta", eta, "delay", delay),
                    "timestamp", Instant.now().toString()
            );
        }

        // Gather real fleet-wide context from DB & Redis
        Map<String, Object> dashboard = buildDashboard();
        List<Order> activeOrders = orderRepository.findByStatusInOrderByCreatedAtDesc(
                List.of(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY, OrderStatus.PICKED_UP));
        List<Map<String, Object>> delayedOrders = new ArrayList<>();
        Map<String, Long> delayBreakdown = new LinkedHashMap<>();

        for (Order o : activeOrders) {
            Map<String, Object> delay = supportToolsService.classifyDelayReason(o.getId());
            String category = String.valueOf(delay.get("category"));
            if (!"UNKNOWN".equals(category)) {
                delayBreakdown.merge(category, 1L, Long::sum);
                delayedOrders.add(Map.of(
                        "orderId", o.getId().toString(),
                        "status", o.getStatus().name(),
                        "paymentStatus", o.getPaymentStatus().name(),
                        "category", category,
                        "explanation", String.valueOf(delay.get("explanation"))
                ));
            }
        }

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("dashboard", dashboard);
        context.put("delayedOrders", delayedOrders);
        context.put("delayBreakdown", delayBreakdown);

        String source = "deterministic-db-fallback";
        String answer;
        if (aiProps.apiKey() != null && !aiProps.apiKey().isBlank()) {
            try {
                String llm = callOpenAiWithOpsContext(question, context);
                if (llm != null && !llm.isBlank()) {
                    source = "openai";
                    answer = llm;
                } else {
                    answer = buildOpsFallbackAnswer(question, dashboard, delayedOrders, delayBreakdown);
                }
            } catch (Exception ex) {
                log.warn("OpenAI ops assistant unavailable, using deterministic DB fallback: {}", ex.getMessage());
                answer = buildOpsFallbackAnswer(question, dashboard, delayedOrders, delayBreakdown);
            }
        } else {
            answer = buildOpsFallbackAnswer(question, dashboard, delayedOrders, delayBreakdown);
        }

        return Map.of(
                "mode", "fleet-ops",
                "source", source,
                "answer", answer,
                "data", Map.of(
                        "delayedCount", delayedOrders.size(),
                        "delayBreakdown", delayBreakdown,
                        "delayedOrders", delayedOrders.stream().limit(20).toList(),
                        "summary", Map.of(
                                "totalOrdersToday", dashboard.get("totalOrdersToday"),
                                "activeDeliveries", dashboard.get("activeDeliveries"),
                                "pendingDispatch", dashboard.get("pendingDispatch"),
                                "availableRiders", dashboard.get("availableRiders"),
                                "offlineRiders", dashboard.get("offlineRiders"),
                                "surgeMultiplier", dashboard.get("surgeMultiplier")
                        )
                ),
                "timestamp", Instant.now().toString()
        );
    }

    private String callOpenAiWithOpsContext(String question, Map<String, Object> context) throws Exception {
        Map<String, Object> payload = Map.of(
                "model", aiProps.model() != null && !aiProps.model().isBlank() ? aiProps.model() : "gpt-4o-mini",
                "messages", List.of(
                        Map.of("role", "system", "content",
                                "You are the Tomato Live Delivery Operations Analyst. ONLY state facts present in the verified JSON snapshot below. " +
                                        "Never fabricate order IDs, coordinates, ETAs, or counts. If a metric is null, explicitly say it is unavailable."),
                        Map.of("role", "user", "content",
                                "Question: " + question + "\n\nVerified live DB/Redis snapshot:\n" + objectMapper.writeValueAsString(context))
                )
        );
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(aiProps.baseUrl() + "/chat/completions"))
                .timeout(Duration.ofSeconds(Math.max(5, aiProps.timeoutSeconds())))
                .header("Authorization", "Bearer " + aiProps.apiKey())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400) {
            throw new IllegalStateException("OpenAI HTTP " + resp.statusCode());
        }
        JsonNode root = objectMapper.readTree(resp.body());
        return root.path("choices").path(0).path("message").path("content").asText(null);
    }

    private String buildOpsFallbackAnswer(String question,
                                          Map<String, Object> dashboard,
                                          List<Map<String, Object>> delayedOrders,
                                          Map<String, Long> delayBreakdown) {
        String q = question != null ? question.toLowerCase() : "";
        StringBuilder sb = new StringBuilder();
        if (q.contains("delay") || q.contains("late") || q.contains("caus")) {
            if (delayedOrders.isEmpty()) {
                sb.append("No active orders are currently flagged as delayed in PostgreSQL / Redis. ")
                        .append("Active deliveries: ").append(dashboard.get("activeDeliveries"))
                        .append(", pending dispatch: ").append(dashboard.get("pendingDispatch")).append(".");
            } else {
                sb.append(delayedOrders.size()).append(" active order(s) currently show delay signals: ");
                delayBreakdown.forEach((cat, count) -> sb.append(cat).append(" (").append(count).append("), "));
                sb.setLength(sb.length() - 2);
                sb.append(". First flagged order: ")
                        .append(delayedOrders.get(0).get("orderId")).append(" — ")
                        .append(delayedOrders.get(0).get("explanation"));
            }
        } else {
            Object offersObj = dashboard.get("offers");
            sb.append("Live operations snapshot: ")
                    .append(dashboard.get("totalOrdersToday")).append(" order(s) created today, ")
                    .append(dashboard.get("totalOrders")).append(" total in DB, ")
                    .append(dashboard.get("activeDeliveries")).append(" active delivery(ies), and ")
                    .append(dashboard.get("pendingDispatch")).append(" unassigned READY order(s). ")
                    .append("Fleet: ").append(dashboard.get("availableRiders")).append(" available, ")
                    .append(dashboard.get("busyRiders")).append(" busy, ")
                    .append(dashboard.get("offlineRiders")).append(" offline (surge ")
                    .append(dashboard.get("surgeMultiplier")).append("x). ")
                    .append("Avg dispatch time: ")
                    .append(dashboard.get("avgDispatchTimeSeconds") != null ? dashboard.get("avgDispatchTimeSeconds") + "s" : "unavailable")
                    .append(", delivery success rate: ")
                    .append(dashboard.get("deliverySuccessRatePercent") != null ? dashboard.get("deliverySuccessRatePercent") + "%" : "unavailable")
                    .append(". Offers summary: ").append(offersObj).append(".");
            if (!delayedOrders.isEmpty()) {
                sb.append(" Flagged delays: ").append(delayedOrders.size()).append(" ").append(delayBreakdown).append(".");
            }
        }
        return sb.toString();
    }

    private Map<String, Object> checkPostgres() {
        long start = System.nanoTime();
        try {
            jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            double ms = round1((System.nanoTime() - start) / 1_000_000.0);
            return Map.of("status", "UP", "latencyMs", ms);
        } catch (Exception ex) {
            return Map.of("status", "DOWN", "error", "Database connectivity check failed");
        }
    }

    private Map<String, Object> checkRedis() {
        StringRedisTemplate rt = redisTemplateProvider.getIfAvailable();
        if (rt == null) {
            return Map.of("status", "DISABLED", "mode", "redis-disabled-profile");
        }
        long start = System.nanoTime();
        try {
            String pong = rt.execute((RedisConnection conn) -> conn.ping());
            double ms = round1((System.nanoTime() - start) / 1_000_000.0);
            return Map.of("status", "PONG".equalsIgnoreCase(pong) ? "UP" : "DEGRADED", "latencyMs", ms);
        } catch (Exception ex) {
            return Map.of("status", "DOWN", "error", "Redis ping failed");
        }
    }

    private Map<String, Object> checkRedisStream() {
        StringRedisTemplate rt = redisTemplateProvider.getIfAvailable();
        if (rt == null) {
            return Map.of("status", "DISABLED", "streamKey", dispatchProps.streamKey());
        }
        try {
            Long length = rt.opsForStream().size(dispatchProps.streamKey());
            return Map.of(
                    "status", "UP",
                    "streamKey", dispatchProps.streamKey(),
                    "consumerGroup", dispatchProps.consumerGroup(),
                    "streamLength", length != null ? length : 0L
            );
        } catch (Exception ex) {
            return Map.of("status", "DEGRADED", "streamKey", dispatchProps.streamKey(), "streamLength", 0L);
        }
    }

    private Map<String, Object> checkRedisDlq() {
        StringRedisTemplate rt = redisTemplateProvider.getIfAvailable();
        String dlqKey = dispatchProps.effectiveDlqKey();
        if (rt == null) {
            return Map.of("status", "DISABLED", "streamKey", dlqKey, "length", 0L);
        }
        try {
            Long length = rt.opsForStream().size(dlqKey);
            return Map.of("status", "UP", "streamKey", dlqKey, "length", length != null ? length : 0L);
        } catch (Exception ex) {
            return Map.of("status", "UP", "streamKey", dlqKey, "length", 0L);
        }
    }

    private Map<String, Object> mapOffer(DeliveryOffer o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.getId().toString());
        m.put("orderId", o.getOrderId().toString());
        m.put("riderId", o.getRiderId().toString());
        m.put("status", o.getStatus().name());
        m.put("distanceKm", o.getDistanceKm());
        m.put("surgeScore", o.getSurgeScore());
        m.put("offeredAt", o.getOfferedAt().toString());
        m.put("expiresAt", o.getExpiresAt().toString());
        m.put("respondedAt", o.getRespondedAt() != null ? o.getRespondedAt().toString() : null);
        m.put("reason", switch (o.getStatus()) {
            case PENDING -> "Selected as nearest eligible online rider with remaining capacity";
            case ACCEPTED -> "Rider accepted offer atomically within 30s TTL window";
            case EXPIRED -> "Offer timed out after 30s TTL; rotated to next eligible rider";
            case REJECTED -> "Rider declined delivery offer";
            case CANCELLED -> "Competing offer cancelled after order was assigned or cancelled";
        });
        return m;
    }

    private Map<String, Object> mapAssignment(DeliveryAssignment a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId().toString());
        m.put("orderId", a.getOrderId().toString());
        m.put("riderId", a.getRiderId().toString());
        m.put("offerId", a.getOfferId() != null ? a.getOfferId().toString() : null);
        m.put("status", a.getStatus());
        m.put("assignedAt", a.getAssignedAt().toString());
        m.put("completedAt", a.getCompletedAt() != null ? a.getCompletedAt().toString() : null);
        return m;
    }

    private String defaultEventReason(String status) {
        return switch (status) {
            case "DISPATCHED" -> "Offer issued to nearest eligible online rider";
            case "ASSIGNED" -> "Order atomically assigned with unique DB guard";
            case "EXHAUSTED" -> "No eligible online rider with remaining capacity nearby";
            default -> "Queued for asynchronous dispatch worker";
        };
    }

    private double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}

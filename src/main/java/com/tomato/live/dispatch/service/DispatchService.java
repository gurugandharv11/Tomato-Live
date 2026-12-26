package com.tomato.live.dispatch.service;

import com.tomato.live.common.exception.ApiException;
import com.tomato.live.config.AppProperties;
import com.tomato.live.dispatch.entity.DeliveryAssignment;
import com.tomato.live.dispatch.entity.DeliveryOffer;
import com.tomato.live.dispatch.entity.DispatchEvent;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DeliveryAssignmentRepository;
import com.tomato.live.dispatch.repository.DeliveryOfferRepository;
import com.tomato.live.dispatch.repository.DispatchEventRepository;
import com.tomato.live.location.service.NearbyRider;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.rider.entity.Rider;
import com.tomato.live.rider.entity.RiderStatus;
import com.tomato.live.rider.repository.RiderRepository;
import com.tomato.live.tracking.dto.TrackingEvent;
import com.tomato.live.tracking.service.EtaService;
import com.tomato.live.tracking.service.TrackingEventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final RiderLocationStore locationStore;
    private final DeliveryOfferRepository offerRepository;
    private final DeliveryAssignmentRepository assignmentRepository;
    private final DispatchEventRepository dispatchEventRepository;
    private final EtaService etaService;
    private final TrackingEventBus trackingEventBus;
    private final AppProperties.Dispatch dispatchProps;
    private final BatchingCompatibilityService batchingService;
    private final TransactionTemplate requiresNewTx;

    public DispatchService(OrderRepository orderRepository,
                           RestaurantRepository restaurantRepository,
                           RiderRepository riderRepository,
                           RiderLocationStore locationStore,
                           DeliveryOfferRepository offerRepository,
                           DeliveryAssignmentRepository assignmentRepository,
                           DispatchEventRepository dispatchEventRepository,
                           EtaService etaService,
                           TrackingEventBus trackingEventBus,
                           AppProperties.Dispatch dispatchProps,
                           BatchingCompatibilityService batchingService,
                           PlatformTransactionManager transactionManager) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.locationStore = locationStore;
        this.offerRepository = offerRepository;
        this.assignmentRepository = assignmentRepository;
        this.dispatchEventRepository = dispatchEventRepository;
        this.etaService = etaService;
        this.trackingEventBus = trackingEventBus;
        this.dispatchProps = dispatchProps;
        this.batchingService = batchingService;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Attempts to create one delivery offer for the nearest eligible available rider.
     * Protected by pessimistic row lock on orders + unique pending offer constraint.
     */
    @Transactional
    public Optional<DeliveryOffer> dispatchOrder(UUID orderId) {
        Instant now = Instant.now();
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null) {
            log.warn("Dispatch skipped: order {} not found", orderId);
            return Optional.empty();
        }
        if (order.getStatus() != OrderStatus.READY || order.getAssignedRiderId() != null) {
            return Optional.empty();
        }
        if (assignmentRepository.existsByOrderId(orderId)) {
            return Optional.empty();
        }

        // Check existing pending offer
        Optional<DeliveryOffer> existingPending = offerRepository.findFirstByOrderIdAndStatus(orderId, OfferStatus.PENDING);
        if (existingPending.isPresent()) {
            DeliveryOffer current = existingPending.get();
            if (current.getExpiresAt().isAfter(now)) {
                return Optional.of(current);
            }
            offerRepository.markExpired(current.getId(), now);
        }

        Restaurant restaurant = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
        if (restaurant == null) {
            recordDispatchEvent(orderId, "EXHAUSTED", "Restaurant not found");
            return Optional.empty();
        }

        List<DeliveryOffer> allOffers = offerRepository.findByOrderId(orderId);
        int maxAttempts = dispatchProps.effectiveMaxDispatchAttemptsPerOrder();
        if (allOffers.size() >= maxAttempts) {
            recordDispatchEvent(orderId, "EXHAUSTED",
                    "Max dispatch attempts (" + maxAttempts + ") reached for order");
            return Optional.empty();
        }

        // Track last EXPIRED/REJECTED timestamp per rider so riders enter a cooldown instead
        // of being permanently banned from future dispatch retries.
        Map<UUID, Instant> lastFailedOfferAt = new HashMap<>();
        Set<UUID> previouslyOfferedRiders = new HashSet<>();
        for (DeliveryOffer o : allOffers) {
            previouslyOfferedRiders.add(o.getRiderId());
            if (o.getStatus() == OfferStatus.EXPIRED || o.getStatus() == OfferStatus.REJECTED) {
                Instant failedAt = o.getRespondedAt() != null ? o.getRespondedAt() : o.getExpiresAt();
                lastFailedOfferAt.merge(o.getRiderId(), failedAt,
                        (prev, cur) -> cur.isAfter(prev) ? cur : prev);
            }
        }

        // Compute live surge multiplier based on unassigned READY orders vs active riders
        long unassignedReady = orderRepository.countByStatusAndAssignedRiderIdIsNull(OrderStatus.READY);
        long activeRiders = Math.max(1L, riderRepository.countByStatusIn(List.of(RiderStatus.ONLINE, RiderStatus.BUSY)));
        double surgeMultiplier = Math.max(1.0, (double) unassignedReady / activeRiders);
        // Real surge behavior: widen search radius within safe configured cap (max 25 km)
        double effectiveRadiusKm = batchingService.computeEffectiveSearchRadiusKm(surgeMultiplier);

        List<NearbyRider> candidates = locationStore.findNearby(
                restaurant.getLat(),
                restaurant.getLng(),
                effectiveRadiusKm,
                dispatchProps.maxCandidates()
        );

        Instant offlineCutoff = now.minusSeconds(dispatchProps.riderOfflineSeconds());
        Instant cooldownCutoff = now.minusSeconds(dispatchProps.effectiveExpiredRiderCooldownSeconds());
        ScoredCandidate best = null;
        int skippedInCooldown = 0;
        int skippedAtCapacity = 0;
        int skippedIncompatibleBatch = 0;

        for (NearbyRider nearby : candidates) {
            Instant failedAt = lastFailedOfferAt.get(nearby.riderId());
            if (failedAt != null && failedAt.isAfter(cooldownCutoff)) {
                skippedInCooldown++;
                continue;
            }
            if (nearby.lastSeenAt() != null && nearby.lastSeenAt().isBefore(offlineCutoff)) {
                continue;
            }
            Rider rider = riderRepository.findById(nearby.riderId()).orElse(null);
            if (rider == null || rider.getStatus() == RiderStatus.OFFLINE) {
                continue;
            }
            if (rider.getLastSeenAt() != null && rider.getLastSeenAt().isBefore(offlineCutoff)
                    && nearby.lastSeenAt() == null) {
                continue;
            }
            if (rider.remainingCapacity() <= 0) {
                skippedAtCapacity++;
                continue;
            }
            // Avoid dogpiling offers onto riders already saturated with active pending offers
            long pendingOffers = offerRepository.countByRiderIdAndStatusAndExpiresAtAfter(
                    rider.getId(), OfferStatus.PENDING, now);
            if (rider.remainingCapacity() - pendingOffers <= 0) {
                skippedAtCapacity++;
                continue;
            }

            // Real 2-order batching compatibility check when rider already carries an active order
            String batchNote = null;
            if (rider.getActiveOrders() > 0) {
                if (rider.getActiveOrders() >= BatchingCompatibilityService.MAX_BATCH_SIZE) {
                    skippedAtCapacity++;
                    continue;
                }
                List<Order> riderActive = orderRepository.findByAssignedRiderIdAndStatusInOrderByCreatedAtAsc(
                        rider.getId(), List.of(OrderStatus.READY, OrderStatus.PICKED_UP));
                if (!riderActive.isEmpty()) {
                    Order existing = riderActive.get(0);
                    Restaurant existingRest = restaurantRepository.findById(existing.getRestaurantId()).orElse(null);
                    BatchingCompatibilityService.BatchDecision decision =
                            batchingService.evaluate(existing, existingRest, order, restaurant);
                    if (!decision.compatible()) {
                        skippedIncompatibleBatch++;
                        continue;
                    }
                    batchNote = decision.reason();
                }
            }

            // Prefer riders who have never received an offer for this order over cooldown-elapsed retries
            double retryPenalty = previouslyOfferedRiders.contains(rider.getId()) ? 100.0 : 0.0;
            double batchingPenalty = (rider.getActiveOrders() + pendingOffers) * 0.35;
            double score = nearby.distanceKm() + batchingPenalty + retryPenalty;
            if (best == null || score < best.score()) {
                best = new ScoredCandidate(rider, nearby.distanceKm(), score, surgeMultiplier, batchNote);
            }
        }

        if (best == null) {
            String reason;
            if (candidates.isEmpty()) {
                reason = String.format("No nearby riders found within %.1f km (surge=%.2fx)", effectiveRadiusKm, surgeMultiplier);
            } else if (skippedInCooldown > 0 && skippedAtCapacity == 0 && skippedIncompatibleBatch == 0) {
                reason = "All " + skippedInCooldown + " eligible nearby rider(s) are in cooldown after expired/rejected offers";
            } else if (skippedAtCapacity > 0 && skippedInCooldown == 0 && skippedIncompatibleBatch == 0) {
                reason = "All " + skippedAtCapacity + " nearby online rider(s) are at capacity or have full pending offers";
            } else {
                reason = String.format("No eligible online rider available (cooldown=%d, atCapacity=%d, incompatibleBatch=%d, radius=%.1fkm)",
                        skippedInCooldown, skippedAtCapacity, skippedIncompatibleBatch, effectiveRadiusKm);
            }
            recordDispatchEvent(orderId, "EXHAUSTED", reason);
            return Optional.empty();
        }

        Instant expiresAt = now.plusSeconds(dispatchProps.offerTtlSeconds());
        DeliveryOffer offer = new DeliveryOffer(
                UUID.randomUUID(),
                orderId,
                best.rider().getId(),
                round3(best.distanceKm()),
                round3(best.surgeMultiplier()),
                now,
                expiresAt
        );
        try {
            DeliveryOffer saved = offerRepository.saveAndFlush(offer);
            String decisionNote = null;
            if (best.batchNote() != null) {
                decisionNote = best.batchNote();
            } else if (surgeMultiplier > 1.0) {
                decisionNote = String.format("Surge %.2fx widened search radius to %.1fkm", surgeMultiplier, effectiveRadiusKm);
            }
            recordDispatchEvent(orderId, "DISPATCHED", decisionNote);
            log.info("Created delivery offer {} for order {} -> rider {} (dist={}km, surge={}x, radius={}km, expires={})",
                    saved.getId(), orderId, best.rider().getId(), saved.getDistanceKm(), saved.getSurgeScore(), effectiveRadiusKm, expiresAt);
            return Optional.of(saved);
        } catch (DataIntegrityViolationException ex) {
            // Another worker already inserted a pending offer concurrently — safe no-op
            return offerRepository.findFirstByOrderIdAndStatus(orderId, OfferStatus.PENDING);
        }
    }

    /**
     * Atomically accepts a delivery offer.
     * Guarantees:
     * 1. No order is ever assigned to two riders (row lock + atomic UPDATE + UNIQUE order_id).
     * 2. No rider ever exceeds capacity (atomic conditional UPDATE + CHECK constraint).
     * 3. Expired offers are rejected cleanly with 410 GONE.
     */
    @Transactional
    public Map<String, Object> acceptOffer(UUID riderId, UUID offerId) {
        Instant now = Instant.now();

        // Lookup offer first to obtain orderId for deterministic locking order (order -> offer -> rider)
        DeliveryOffer lookup = offerRepository.findById(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Delivery offer not found"));

        if (!lookup.getRiderId().equals(riderId)) {
            throw ApiException.forbidden("OFFER_OWNERSHIP_DENIED", "This offer does not belong to the authenticated rider");
        }

        // Lock order row first to eliminate cross-offer race conditions on the same order
        Order order = orderRepository.findByIdForUpdate(lookup.getOrderId())
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order no longer exists"));

        DeliveryOffer offer = offerRepository.findById(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Delivery offer not found"));

        if (offer.getStatus() == OfferStatus.EXPIRED || !offer.getExpiresAt().isAfter(now)) {
            if (offer.getStatus() == OfferStatus.PENDING) {
                offerRepository.markExpired(offerId, now);
            }
            throw ApiException.gone("OFFER_EXPIRED", "Delivery offer has expired and can no longer be accepted");
        }

        if (offer.getStatus() != OfferStatus.PENDING) {
            throw ApiException.conflict("OFFER_NOT_PENDING", "Offer is already " + offer.getStatus());
        }

        if (order.getStatus() != OrderStatus.READY) {
            throw ApiException.conflict("ORDER_NOT_READY", "Order is no longer available for pickup assignment");
        }

        if (order.getAssignedRiderId() != null || assignmentRepository.existsByOrderId(order.getId())) {
            offerRepository.cancelOtherPendingOffers(order.getId(), offerId, now);
            throw ApiException.conflict("ORDER_ALREADY_ASSIGNED", "Order has already been assigned to another rider");
        }

        // Step 1: Atomically claim offer PENDING -> ACCEPTED (if unexpired)
        int offerUpdated = offerRepository.tryAcceptOffer(offerId, riderId, now);
        if (offerUpdated != 1) {
            throw ApiException.conflict("OFFER_ACCEPT_FAILED", "Offer could not be accepted (already claimed or expired)");
        }

        // Step 2: Atomically reserve rider capacity (active_orders < capacity and status != OFFLINE)
        int capacityReserved = riderRepository.tryReserveCapacity(riderId, now);
        if (capacityReserved != 1) {
            throw ApiException.conflict("RIDER_CAPACITY_EXCEEDED", "Rider is offline or has reached maximum delivery capacity");
        }

        // Step 3: Atomically assign order (READY and assigned_rider_id IS NULL)
        int orderAssigned = orderRepository.tryAssignRider(order.getId(), riderId, now);
        if (orderAssigned != 1) {
            throw ApiException.conflict("ORDER_ALREADY_ASSIGNED", "Order was concurrently assigned to another rider");
        }

        // Step 4: Persist unique assignment record (enforced by DB UNIQUE(order_id))
        DeliveryAssignment assignment = new DeliveryAssignment(UUID.randomUUID(), order.getId(), riderId, offerId, now);
        try {
            assignmentRepository.saveAndFlush(assignment);
        } catch (DataIntegrityViolationException ex) {
            throw ApiException.conflict("ORDER_ALREADY_ASSIGNED", "Order assignment already exists");
        }

        // Step 5: Cancel any competing pending offers
        offerRepository.cancelOtherPendingOffers(order.getId(), offerId, now);
        recordDispatchEvent(order.getId(), "ASSIGNED", null);

        // Refresh tracking + multi-order ETA streams for ALL active orders carried by this rider (batch-safe)
        List<Order> riderActiveOrders = orderRepository.findByAssignedRiderIdAndStatusInOrderByCreatedAtAsc(
                riderId, List.of(OrderStatus.READY, OrderStatus.PICKED_UP));
        if (riderActiveOrders.isEmpty()) {
            Order refreshed = orderRepository.findById(order.getId()).orElse(order);
            publishAfterCommit(etaService.buildSnapshot(refreshed));
        } else {
            for (Order activeOrder : riderActiveOrders) {
                publishAfterCommit(etaService.buildSnapshot(activeOrder));
            }
        }

        log.info("Order {} assigned to rider {} via offer {}", order.getId(), riderId, offerId);
        return Map.of(
                "assignment_id", assignment.getId().toString(),
                "offer_id", offerId.toString(),
                "order_id", order.getId().toString(),
                "rider_id", riderId.toString(),
                "status", "ASSIGNED"
        );
    }

    /**
     * Expires overdue PENDING offers independently — one short REQUIRES_NEW transaction per offer,
     * strictly locking the ORDER row first (matching acceptOffer and dispatchOrder) to prevent
     * cross-offer deadlocks and avoid rolling back the entire batch on a single failure.
     */
    public int expireOverdueOffers() {
        Instant scanTime = Instant.now();
        List<DeliveryOffer> overdue = offerRepository.findByStatusAndExpiresAtLessThanEqual(OfferStatus.PENDING, scanTime);
        int count = 0;
        for (DeliveryOffer snapshot : overdue) {
            UUID offerId = snapshot.getId();
            UUID orderId = snapshot.getOrderId();
            UUID riderId = snapshot.getRiderId();
            try {
                boolean expired = Boolean.TRUE.equals(requiresNewTx.execute(status -> {
                    Instant now = Instant.now();
                    // Consistent lock acquisition order: ORDER -> OFFER
                    if (orderRepository.findByIdForUpdate(orderId).isEmpty()) {
                        return false;
                    }
                    DeliveryOffer offer = offerRepository.findById(offerId).orElse(null);
                    if (offer == null || offer.getStatus() != OfferStatus.PENDING || offer.getExpiresAt().isAfter(now)) {
                        return false;
                    }
                    return offerRepository.markExpired(offerId, now) == 1;
                }));
                if (expired) {
                    count++;
                    log.info("Expired offer {} for order {} rider {}", offerId, orderId, riderId);
                    try {
                        requiresNewTx.executeWithoutResult(status -> dispatchOrder(orderId));
                    } catch (Exception dispatchEx) {
                        log.warn("Re-dispatch after expiring offer {} failed for order {}: {}",
                                offerId, orderId, dispatchEx.getMessage());
                    }
                }
            } catch (Exception ex) {
                log.warn("Failed to process expiry for offer {} (order {}): {}", offerId, orderId, ex.getMessage());
            }
        }
        return count;
    }

    private void recordDispatchEvent(UUID orderId, String status, String error) {
        DispatchEvent event = new DispatchEvent(UUID.randomUUID(), orderId, "ORDER_READY");
        event.markAttempt(status, error);
        dispatchEventRepository.save(event);
    }

    private void publishAfterCommit(TrackingEvent event) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    trackingEventBus.publish(event);
                }
            });
        } else {
            trackingEventBus.publish(event);
        }
    }

    private double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private record ScoredCandidate(Rider rider, double distanceKm, double score, double surgeMultiplier, String batchNote) {}
}

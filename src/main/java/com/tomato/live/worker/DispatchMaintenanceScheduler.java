package com.tomato.live.worker;

import com.tomato.live.config.AppProperties;
import com.tomato.live.dispatch.service.DispatchService;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.rider.repository.RiderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Scheduled maintenance jobs running on a 5-thread pool (spring.task.scheduling.pool.size=5)
 * with non-overlap guards and failure isolation so one slow job never blocks or crashes another.
 */
@Component
@ConditionalOnProperty(name = "app.dispatch.enable-scheduler", havingValue = "true", matchIfMissing = true)
public class DispatchMaintenanceScheduler {

    private static final Logger log = LoggerFactory.getLogger(DispatchMaintenanceScheduler.class);

    private final DispatchService dispatchService;
    private final RiderLocationStore locationStore;
    private final RiderRepository riderRepository;
    private final OrderRepository orderRepository;
    private final AppProperties.Dispatch dispatchProps;

    private final AtomicBoolean expiryRunning = new AtomicBoolean(false);
    private final AtomicBoolean orphanRetryRunning = new AtomicBoolean(false);
    private final AtomicBoolean offlineEvictRunning = new AtomicBoolean(false);

    public DispatchMaintenanceScheduler(DispatchService dispatchService,
                                        RiderLocationStore locationStore,
                                        RiderRepository riderRepository,
                                        OrderRepository orderRepository,
                                        AppProperties.Dispatch dispatchProps) {
        this.dispatchService = dispatchService;
        this.locationStore = locationStore;
        this.riderRepository = riderRepository;
        this.orderRepository = orderRepository;
        this.dispatchProps = dispatchProps;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.expiry-check-interval-ms:2000}")
    public void processExpiredOffers() {
        if (!expiryRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            int expired = dispatchService.expireOverdueOffers();
            if (expired > 0) {
                log.info("Scheduler expired and retried {} overdue delivery offer(s)", expired);
            }
        } catch (Exception ex) {
            log.error("Expired offer sweep failed (will retry next tick): {}", ex.getMessage(), ex);
        } finally {
            expiryRunning.set(false);
        }
    }

    /**
     * Outbox/safety-net recovery: retries unassigned READY orders whose Redis publish
     * may have dropped or that previously found no eligible online rider.
     */
    @Scheduled(fixedDelayString = "${app.dispatch.orphan-retry-interval-ms:10000}")
    public void retryUnassignedReadyOrders() {
        if (!orphanRetryRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            // Prioritize oldest READY orders first to prevent starvation under high demand / surge
            List<Order> readyUnassigned = orderRepository.findByStatusInOrderByCreatedAtDesc(List.of(OrderStatus.READY))
                    .stream()
                    .filter(o -> o.getAssignedRiderId() == null)
                    .sorted(java.util.Comparator.comparing(o -> o.getReadyAt() != null ? o.getReadyAt() : o.getCreatedAt()))
                    .toList();
            for (Order order : readyUnassigned) {
                try {
                    dispatchService.dispatchOrder(order.getId());
                } catch (Exception ex) {
                    log.debug("Safety-net dispatch retry skipped for {}: {}", order.getId(), ex.getMessage());
                }
            }
        } catch (Exception ex) {
            log.error("Orphan READY order retry sweep failed (will retry next tick): {}", ex.getMessage(), ex);
        } finally {
            orphanRetryRunning.set(false);
        }
    }

    @Scheduled(fixedDelayString = "${app.dispatch.offline-check-interval-ms:10000}")
    @Transactional
    public void evictStaleRiders() {
        if (!offlineEvictRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            Instant now = Instant.now();
            List<UUID> staleIds = locationStore.findAndEvictStaleRiders(
                    Duration.ofSeconds(dispatchProps.riderOfflineSeconds()), now);
            for (UUID riderId : staleIds) {
                int changed = riderRepository.markOffline(riderId, now);
                if (changed > 0) {
                    log.info("Marked rider {} OFFLINE due to missing location heartbeat (> {}s)",
                            riderId, dispatchProps.riderOfflineSeconds());
                }
            }
        } catch (Exception ex) {
            log.error("Stale rider eviction sweep failed (will retry next tick): {}", ex.getMessage(), ex);
        } finally {
            offlineEvictRunning.set(false);
        }
    }
}

package com.tomato.live.worker;

import com.tomato.live.config.AppProperties;
import com.tomato.live.dispatch.service.DispatchService;
import com.tomato.live.location.service.RiderLocationStore;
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

/**
 * Scheduled maintenance jobs:
 * 1. Expire unaccepted delivery offers after 30 seconds and re-dispatch to next eligible rider.
 * 2. Mark riders OFFLINE after 60 seconds without a location heartbeat.
 */
@Component
@ConditionalOnProperty(name = "app.dispatch.enable-scheduler", havingValue = "true", matchIfMissing = true)
public class DispatchMaintenanceScheduler {

    private static final Logger log = LoggerFactory.getLogger(DispatchMaintenanceScheduler.class);

    private final DispatchService dispatchService;
    private final RiderLocationStore locationStore;
    private final RiderRepository riderRepository;
    private final AppProperties.Dispatch dispatchProps;

    public DispatchMaintenanceScheduler(DispatchService dispatchService,
                                        RiderLocationStore locationStore,
                                        RiderRepository riderRepository,
                                        AppProperties.Dispatch dispatchProps) {
        this.dispatchService = dispatchService;
        this.locationStore = locationStore;
        this.riderRepository = riderRepository;
        this.dispatchProps = dispatchProps;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.expiry-check-interval-ms:2000}")
    public void processExpiredOffers() {
        int expired = dispatchService.expireOverdueOffers();
        if (expired > 0) {
            log.info("Scheduler expired and retried {} overdue delivery offer(s)", expired);
        }
    }

    @Scheduled(fixedDelayString = "${app.dispatch.offline-check-interval-ms:10000}")
    @Transactional
    public void evictStaleRiders() {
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
    }
}

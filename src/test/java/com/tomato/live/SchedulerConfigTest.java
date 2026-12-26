package com.tomato.live;

import com.tomato.live.config.AppProperties;
import com.tomato.live.dispatch.service.DispatchService;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.rider.repository.RiderRepository;
import com.tomato.live.worker.DispatchMaintenanceScheduler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestRedisAdapters.class)
class SchedulerConfigTest {

    @Autowired private Environment environment;

    @Test
    @DisplayName("spring.task.scheduling.pool.size is configured to 5")
    void schedulingPoolSizeIsFive() {
        assertThat(environment.getProperty("spring.task.scheduling.pool.size", Integer.class))
                .isEqualTo(5);
        assertThat(environment.getProperty("spring.task.scheduling.thread-name-prefix"))
                .isEqualTo("tomato-sched-");
    }

    @Test
    @DisplayName("Scheduled jobs catch and recover from runtime exceptions without crashing scheduler")
    void scheduledJobsRecoverFromFailures() {
        DispatchService dispatchService = mock(DispatchService.class);
        when(dispatchService.expireOverdueOffers()).thenThrow(new RuntimeException("transient DB error"));
        OrderRepository orderRepo = mock(OrderRepository.class);
        when(orderRepo.findByStatusInOrderByCreatedAtDesc(org.mockito.ArgumentMatchers.anyList()))
                .thenThrow(new RuntimeException("transient read error"));
        RiderLocationStore locStore = mock(RiderLocationStore.class);
        when(locStore.findAndEvictStaleRiders(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenThrow(new RuntimeException("transient redis error"));

        AppProperties.Dispatch props = new AppProperties.Dispatch(
                30, 60, 15.0, 100, "s", "d", "g", 5, 15, 60, 20, 24.0, true, true, 500, 2000, 10000);
        DispatchMaintenanceScheduler scheduler = new DispatchMaintenanceScheduler(
                dispatchService, locStore, mock(RiderRepository.class), orderRepo, props);

        assertThatCode(scheduler::processExpiredOffers).doesNotThrowAnyException();
        assertThatCode(scheduler::retryUnassignedReadyOrders).doesNotThrowAnyException();
        assertThatCode(scheduler::evictStaleRiders).doesNotThrowAnyException();
    }
}

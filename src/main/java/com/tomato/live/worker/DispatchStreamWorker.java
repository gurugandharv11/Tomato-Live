package com.tomato.live.worker;

import com.tomato.live.config.AppProperties;
import com.tomato.live.dispatch.service.DispatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Asynchronous Redis Streams consumer worker for order dispatch.
 * Multiple instances can safely run concurrently via consumer group + DB locking guarantees.
 */
@Component
@ConditionalOnProperty(name = {"app.redis.enabled", "app.dispatch.enable-worker"}, havingValue = "true", matchIfMissing = true)
public class DispatchStreamWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchStreamWorker.class);

    private final StringRedisTemplate redisTemplate;
    private final DispatchService dispatchService;
    private final AppProperties.Dispatch dispatchProps;
    private final String consumerName = "worker-" + UUID.randomUUID().toString().substring(0, 8);
    private volatile boolean groupReady = false;

    public DispatchStreamWorker(StringRedisTemplate redisTemplate,
                                DispatchService dispatchService,
                                AppProperties.Dispatch dispatchProps) {
        this.redisTemplate = redisTemplate;
        this.dispatchService = dispatchService;
        this.dispatchProps = dispatchProps;
    }

    @PostConstruct
    public void initGroup() {
        ensureConsumerGroup();
    }

    private void ensureConsumerGroup() {
        if (groupReady) return;
        try {
            redisTemplate.opsForStream().createGroup(dispatchProps.streamKey(), ReadOffset.from("0"), dispatchProps.consumerGroup());
            groupReady = true;
            log.info("Created Redis Stream consumer group '{}' on '{}'", dispatchProps.consumerGroup(), dispatchProps.streamKey());
        } catch (Exception ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : "";
            if (msg.contains("BUSYGROUP")) {
                groupReady = true;
            } else {
                log.debug("Redis Stream group init deferred: {}", msg);
            }
        }
    }

    @Scheduled(fixedDelayString = "${app.dispatch.worker-poll-interval-ms:500}")
    @SuppressWarnings("unchecked")
    public void pollDispatchStream() {
        ensureConsumerGroup();
        if (!groupReady) return;

        try {
            List<MapRecord<String, Object, Object>> messages = redisTemplate.opsForStream().read(
                    Consumer.from(dispatchProps.consumerGroup(), consumerName),
                    StreamReadOptions.empty().count(10).block(Duration.ofMillis(200)),
                    StreamOffset.create(dispatchProps.streamKey(), ReadOffset.lastConsumed())
            );
            if (messages == null || messages.isEmpty()) return;

            for (MapRecord<String, Object, Object> record : messages) {
                try {
                    Map<Object, Object> body = record.getValue();
                    String orderIdRaw = String.valueOf(body.get("orderId"));
                    UUID orderId = UUID.fromString(orderIdRaw);
                    dispatchService.dispatchOrder(orderId);
                    redisTemplate.opsForStream().acknowledge(
                            dispatchProps.streamKey(), dispatchProps.consumerGroup(), record.getId());
                } catch (Exception ex) {
                    log.warn("Error processing dispatch stream record {}: {}", record.getId(), ex.getMessage());
                }
            }
        } catch (Exception ex) {
            log.debug("Redis Stream poll error: {}", ex.getMessage());
        }
    }
}

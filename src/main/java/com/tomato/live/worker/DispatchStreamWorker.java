package com.tomato.live.worker;

import com.tomato.live.config.AppProperties;
import com.tomato.live.dispatch.service.DispatchService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Production Redis Streams consumer worker for asynchronous order dispatch.
 *
 * Reliability guarantees:
 * - Consumer group coordination (multiple worker instances safe with DB row locks).
 * - Walks full cause chain for BUSYGROUP so container restarts cleanly rejoin existing groups.
 * - Pending-message recovery via XPENDING + XCLAIM after worker crash.
 * - Exponential backoff retries before moving poison messages to the Dead-Letter Queue (DLQ).
 * - Graceful shutdown via @PreDestroy stopping further polls cleanly.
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
    private final AtomicBoolean running = new AtomicBoolean(true);

    private final AtomicReference<Instant> lastPollAt = new AtomicReference<>();
    private final AtomicLong processedCount = new AtomicLong(0);
    private final AtomicLong errorCount = new AtomicLong(0);
    private final AtomicLong recoveredCount = new AtomicLong(0);
    private final AtomicLong dlqCount = new AtomicLong(0);
    private final AtomicReference<String> lastError = new AtomicReference<>();
    private final Map<String, RetryState> retryStates = new ConcurrentHashMap<>();

    private final Counter dispatchedCounter;
    private final Counter dispatchErrorCounter;
    private final Counter dlqCounter;
    private final Counter recoveredCounter;

    public DispatchStreamWorker(StringRedisTemplate redisTemplate,
                                DispatchService dispatchService,
                                AppProperties.Dispatch dispatchProps,
                                MeterRegistry meterRegistry) {
        this.redisTemplate = redisTemplate;
        this.dispatchService = dispatchService;
        this.dispatchProps = dispatchProps;
        this.dispatchedCounter = Counter.builder("tomato.dispatch.worker.processed")
                .description("Dispatch stream messages successfully processed").register(meterRegistry);
        this.dispatchErrorCounter = Counter.builder("tomato.dispatch.worker.errors")
                .description("Dispatch stream processing errors").register(meterRegistry);
        this.dlqCounter = Counter.builder("tomato.dispatch.worker.dlq")
                .description("Messages moved to dead-letter queue").register(meterRegistry);
        this.recoveredCounter = Counter.builder("tomato.dispatch.worker.recovered")
                .description("Stale pending messages recovered via XCLAIM").register(meterRegistry);
    }

    @PostConstruct
    public void initGroup() {
        ensureConsumerGroup();
    }

    @PreDestroy
    public void shutdown() {
        running.set(false);
        log.info("Gracefully stopping DispatchStreamWorker consumer={}", consumerName);
    }

    private void ensureConsumerGroup() {
        if (groupReady || !running.get()) return;
        try {
            redisTemplate.opsForStream().createGroup(
                    dispatchProps.streamKey(), ReadOffset.from("0"), dispatchProps.consumerGroup());
            groupReady = true;
            log.info("Created Redis Stream consumer group '{}' on '{}'",
                    dispatchProps.consumerGroup(), dispatchProps.streamKey());
        } catch (Exception ex) {
            if (hasBusyGroupCause(ex)) {
                groupReady = true;
                log.info("Joined existing Redis Stream consumer group '{}' on '{}'",
                        dispatchProps.consumerGroup(), dispatchProps.streamKey());
            } else {
                log.warn("Redis Stream group init deferred: {}", ex.getMessage());
            }
        }
    }

    private boolean hasBusyGroupCause(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            String msg = cur.getMessage() != null ? cur.getMessage() : "";
            if (msg.contains("BUSYGROUP")) return true;
            cur = cur.getCause();
        }
        return false;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.worker-poll-interval-ms:500}")
    @SuppressWarnings("unchecked")
    public void pollDispatchStream() {
        if (!running.get()) return;
        ensureConsumerGroup();
        if (!groupReady) return;

        lastPollAt.set(Instant.now());
        try {
            List<MapRecord<String, Object, Object>> messages = redisTemplate.opsForStream().read(
                    Consumer.from(dispatchProps.consumerGroup(), consumerName),
                    StreamReadOptions.empty().count(10).block(Duration.ofMillis(200)),
                    StreamOffset.create(dispatchProps.streamKey(), ReadOffset.lastConsumed())
            );
            if (messages == null || messages.isEmpty()) return;

            for (MapRecord<String, Object, Object> record : messages) {
                if (!running.get()) return;
                processRecord(record);
            }
        } catch (Exception ex) {
            if (running.get()) {
                errorCount.incrementAndGet();
                dispatchErrorCounter.increment();
                lastError.set(ex.getMessage());
                log.debug("Redis Stream poll error: {}", ex.getMessage());
            }
        }
    }

    /**
     * Periodically inspects pending entries left unacknowledged by crashed/restarted workers,
     * claims idle records, retries with exponential backoff, and dead-letters after max attempts.
     */
    @Scheduled(fixedDelayString = "${app.dispatch.recovery-interval-ms:15000}")
    @SuppressWarnings("unchecked")
    public void recoverPendingMessages() {
        if (!running.get()) return;
        ensureConsumerGroup();
        if (!groupReady) return;

        try {
            Duration minIdle = Duration.ofSeconds(dispatchProps.effectivePendingIdleSeconds());
            PendingMessages pending = redisTemplate.opsForStream().pending(
                    dispatchProps.streamKey(), dispatchProps.consumerGroup(), Range.unbounded(), 25);
            if (pending == null || pending.isEmpty()) return;

            for (PendingMessage entry : pending) {
                if (!running.get()) return;
                if (entry.getElapsedTimeSinceLastDelivery().compareTo(minIdle) < 0) continue;

                String idStr = entry.getIdAsString();
                RetryState state = retryStates.get(idStr);
                if (state != null && Instant.now().isBefore(state.nextAttemptAt())) continue;

                long attempts = Math.max(entry.getTotalDeliveryCount(), state != null ? state.attempts() : 0);
                List<MapRecord<String, Object, Object>> claimed = redisTemplate.opsForStream().claim(
                        dispatchProps.streamKey(),
                        dispatchProps.consumerGroup(),
                        consumerName,
                        minIdle,
                        entry.getId()
                );
                if (claimed == null || claimed.isEmpty()) continue;

                for (MapRecord<String, Object, Object> record : claimed) {
                    if (attempts > dispatchProps.effectiveMaxAttempts()) {
                        moveToDlq(record, attempts, "Exceeded max delivery attempts");
                    } else {
                        recoveredCount.incrementAndGet();
                        recoveredCounter.increment();
                        processRecord(record);
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("Pending message recovery skipped: {}", ex.getMessage());
        }
    }

    private void processRecord(MapRecord<String, Object, Object> record) {
        String idStr = record.getId().getValue();
        try {
            Map<Object, Object> body = record.getValue();
            String orderIdRaw = String.valueOf(body.get("orderId"));
            UUID orderId = UUID.fromString(orderIdRaw);
            dispatchService.dispatchOrder(orderId);
            redisTemplate.opsForStream().acknowledge(
                    dispatchProps.streamKey(), dispatchProps.consumerGroup(), record.getId());
            retryStates.remove(idStr);
            processedCount.incrementAndGet();
            dispatchedCounter.increment();
        } catch (Exception ex) {
            errorCount.incrementAndGet();
            dispatchErrorCounter.increment();
            lastError.set(ex.getMessage());
            RetryState prev = retryStates.get(idStr);
            int nextAttempts = (prev == null ? 0 : prev.attempts()) + 1;
            if (nextAttempts >= dispatchProps.effectiveMaxAttempts()) {
                moveToDlq(record, nextAttempts, ex.getMessage());
            } else {
                long backoffSeconds = Math.min(60L, (long) Math.pow(2, nextAttempts));
                retryStates.put(idStr, new RetryState(nextAttempts, Instant.now().plusSeconds(backoffSeconds)));
                log.warn("Dispatch record {} failed (attempt {}/{}), backing off {}s: {}",
                        idStr, nextAttempts, dispatchProps.effectiveMaxAttempts(), backoffSeconds, ex.getMessage());
            }
        }
    }

    private void moveToDlq(MapRecord<String, Object, Object> record, long attempts, String error) {
        try {
            Map<String, String> dlqPayload = new LinkedHashMap<>();
            record.getValue().forEach((k, v) -> dlqPayload.put(String.valueOf(k), String.valueOf(v)));
            dlqPayload.put("originalStreamId", record.getId().getValue());
            dlqPayload.put("attempts", String.valueOf(attempts));
            dlqPayload.put("error", error != null ? error : "Unknown error");
            dlqPayload.put("deadLetteredAt", Instant.now().toString());
            redisTemplate.opsForStream().add(StreamRecords.string(dlqPayload).withStreamKey(dispatchProps.effectiveDlqKey()));
            redisTemplate.opsForStream().acknowledge(
                    dispatchProps.streamKey(), dispatchProps.consumerGroup(), record.getId());
            retryStates.remove(record.getId().getValue());
            dlqCount.incrementAndGet();
            dlqCounter.increment();
            log.error("Moved dispatch record {} to DLQ '{}' after {} attempts: {}",
                    record.getId().getValue(), dispatchProps.effectiveDlqKey(), attempts, error);
        } catch (Exception ex) {
            log.error("Failed to move record {} to DLQ: {}", record.getId().getValue(), ex.getMessage());
        }
    }

    public Map<String, Object> getWorkerTelemetry() {
        Map<String, Object> telemetry = new LinkedHashMap<>();
        telemetry.put("consumerName", consumerName);
        telemetry.put("consumerGroup", dispatchProps.consumerGroup());
        telemetry.put("streamKey", dispatchProps.streamKey());
        telemetry.put("dlqStreamKey", dispatchProps.effectiveDlqKey());
        telemetry.put("groupReady", groupReady);
        telemetry.put("running", running.get());
        telemetry.put("lastPollAt", lastPollAt.get() != null ? lastPollAt.get().toString() : "");
        telemetry.put("processedCount", processedCount.get());
        telemetry.put("recoveredCount", recoveredCount.get());
        telemetry.put("dlqCount", dlqCount.get());
        telemetry.put("errorCount", errorCount.get());
        telemetry.put("lastError", lastError.get() != null ? lastError.get() : "");
        return telemetry;
    }

    private record RetryState(int attempts, Instant nextAttemptAt) {}
}

package com.tomato.live.tracking.service;

import com.tomato.live.tracking.dto.TrackingEvent;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages live SSE subscriptions per order with:
 * - Zero per-subscriber polling of PostgreSQL
 * - Monotonic SSE event IDs
 * - Bounded per-order replay buffer with configurable TTL for Last-Event-ID reconnects
 * - Automatic expiration of tracking history after DELIVERED / CANCELLED
 * - Periodic heartbeat events so reverse proxies keep streams open
 * - Prometheus active subscriber gauge
 */
@Service
public class TrackingSseService {

    private static final Logger log = LoggerFactory.getLogger(TrackingSseService.class);
    private static final long SSE_TIMEOUT_MS = 30 * 60 * 1000L; // 30 minutes
    private static final int MAX_REPLAY_PER_ORDER = 25;
    private static final int MAX_TRACKED_ORDER_HISTORIES = 5_000;

    private final long replayTtlMillis;
    private final long terminalRetentionMillis;
    private final Map<String, List<SseEmitter>> emittersByOrder = new ConcurrentHashMap<>();
    private final Map<String, Deque<NumberedEvent>> historyByOrder = new ConcurrentHashMap<>();
    private final Map<String, Instant> terminalExpiresAt = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong(0);

    public TrackingSseService(MeterRegistry meterRegistry) {
        this(meterRegistry, 300L, 30L);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TrackingSseService(
            MeterRegistry meterRegistry,
            @Value("${app.tracking.replay-ttl-seconds:300}") long replayTtlSeconds,
            @Value("${app.tracking.terminal-retention-seconds:30}") long terminalRetentionSeconds) {
        this.replayTtlMillis = Math.max(1L, replayTtlSeconds) * 1000L;
        this.terminalRetentionMillis = Math.max(0L, terminalRetentionSeconds) * 1000L;
        Gauge.builder("tomato.sse.active_subscribers", this, TrackingSseService::activeSubscriberCount)
                .description("Currently open SSE tracking connections")
                .register(meterRegistry);
    }

    public SseEmitter subscribe(UUID orderId, TrackingEvent initialSnapshot) {
        return subscribe(orderId, initialSnapshot, null);
    }

    public SseEmitter subscribe(UUID orderId, TrackingEvent initialSnapshot, String lastEventId) {
        String key = orderId.toString();
        pruneExpiredHistoryForOrder(key, Instant.now());
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        emittersByOrder.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(emitter);

        Runnable cleanup = () -> removeEmitter(key, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        // Replay missed unexpired events if client supplies Last-Event-ID
        long afterId = parseEventId(lastEventId);
        boolean replayed = false;
        if (afterId >= 0) {
            Deque<NumberedEvent> ring = historyByOrder.get(key);
            if (ring != null) {
                Instant cutoff = Instant.now().minusMillis(replayTtlMillis);
                for (NumberedEvent item : ring) {
                    if (item.id() > afterId && !item.recordedAt().isBefore(cutoff)) {
                        if (!sendSafely(emitter, "tracking", String.valueOf(item.id()), item.event())) {
                            cleanup.run();
                            return emitter;
                        }
                        replayed = true;
                    }
                }
            }
        }

        if (!replayed && initialSnapshot != null) {
            long id = recordAndGetId(key, initialSnapshot);
            if (!sendSafely(emitter, "tracking", String.valueOf(id), initialSnapshot)) {
                cleanup.run();
            }
        }
        return emitter;
    }

    public void broadcastLocal(TrackingEvent event) {
        long id = recordAndGetId(event.orderId(), event);
        List<SseEmitter> list = emittersByOrder.get(event.orderId());
        if (list != null && !list.isEmpty()) {
            for (SseEmitter emitter : list) {
                if (!sendSafely(emitter, "tracking", String.valueOf(id), event)) {
                    removeEmitter(event.orderId(), emitter);
                }
            }
        }
        if (isTerminalStatus(event.status())) {
            terminalExpiresAt.put(event.orderId(), Instant.now().plusMillis(terminalRetentionMillis));
            if (terminalRetentionMillis == 0L) {
                historyByOrder.remove(event.orderId());
                terminalExpiresAt.remove(event.orderId());
            }
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void sendHeartbeats() {
        if (emittersByOrder.isEmpty()) return;
        Map<String, String> beat = Map.of("type", "heartbeat", "timestamp", Instant.now().toString());
        for (Map.Entry<String, List<SseEmitter>> entry : emittersByOrder.entrySet()) {
            String orderId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().name("heartbeat").data(beat));
                } catch (IOException | IllegalStateException ex) {
                    removeEmitter(orderId, emitter);
                }
            }
        }
    }

    @Scheduled(fixedDelayString = "${app.tracking.history-cleanup-interval-ms:30000}")
    public void cleanupExpiredHistory() {
        Instant now = Instant.now();
        for (String orderId : new ArrayList<>(historyByOrder.keySet())) {
            pruneExpiredHistoryForOrder(orderId, now);
        }
        for (Map.Entry<String, Instant> entry : new ArrayList<>(terminalExpiresAt.entrySet())) {
            if (!entry.getValue().isAfter(now)) {
                historyByOrder.remove(entry.getKey());
                terminalExpiresAt.remove(entry.getKey());
            }
        }
    }

    public int activeSubscriberCount() {
        return emittersByOrder.values().stream().mapToInt(List::size).sum();
    }

    public int trackedHistoryOrderCount() {
        return historyByOrder.size();
    }

    private void pruneExpiredHistoryForOrder(String orderId, Instant now) {
        Instant terminalDeadline = terminalExpiresAt.get(orderId);
        if (terminalDeadline != null && !terminalDeadline.isAfter(now)) {
            historyByOrder.remove(orderId);
            terminalExpiresAt.remove(orderId);
            return;
        }
        Deque<NumberedEvent> ring = historyByOrder.get(orderId);
        if (ring == null) return;
        Instant cutoff = now.minusMillis(replayTtlMillis);
        while (!ring.isEmpty()) {
            NumberedEvent first = ring.peekFirst();
            if (first != null && first.recordedAt().isBefore(cutoff)) {
                ring.pollFirst();
            } else {
                break;
            }
        }
        if (ring.isEmpty()) {
            historyByOrder.remove(orderId, ring);
        }
    }

    private long recordAndGetId(String orderId, TrackingEvent event) {
        long id = sequence.incrementAndGet();
        if (historyByOrder.size() >= MAX_TRACKED_ORDER_HISTORIES && !historyByOrder.containsKey(orderId)) {
            cleanupExpiredHistory();
        }
        Deque<NumberedEvent> ring = historyByOrder.computeIfAbsent(orderId, k -> new ConcurrentLinkedDeque<>());
        ring.addLast(new NumberedEvent(id, event, Instant.now()));
        while (ring.size() > MAX_REPLAY_PER_ORDER) {
            ring.pollFirst();
        }
        return id;
    }

    private boolean isTerminalStatus(String status) {
        return "DELIVERED".equalsIgnoreCase(status) || "CANCELLED".equalsIgnoreCase(status);
    }

    private boolean sendSafely(SseEmitter emitter, String eventName, String id, Object data) {
        try {
            emitter.send(SseEmitter.event().id(id).name(eventName).data(data));
            return true;
        } catch (IOException | IllegalStateException ex) {
            log.debug("SSE send failed for event {}: {}", id, ex.getMessage());
            return false;
        }
    }

    private long parseEventId(String raw) {
        if (raw == null || raw.isBlank()) return -1L;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }

    private void removeEmitter(String orderId, SseEmitter emitter) {
        List<SseEmitter> list = emittersByOrder.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emittersByOrder.remove(orderId, list);
            }
        }
    }

    private record NumberedEvent(long id, TrackingEvent event, Instant recordedAt) {}
}

package com.tomato.live.tracking.service;

import com.tomato.live.tracking.dto.TrackingEvent;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * - Bounded per-order replay buffer for Last-Event-ID reconnect support
 * - Periodic heartbeat events so reverse proxies keep streams open
 * - Prometheus active subscriber gauge
 */
@Service
public class TrackingSseService {

    private static final Logger log = LoggerFactory.getLogger(TrackingSseService.class);
    private static final long SSE_TIMEOUT_MS = 30 * 60 * 1000L; // 30 minutes
    private static final int MAX_REPLAY_PER_ORDER = 25;

    private final Map<String, List<SseEmitter>> emittersByOrder = new ConcurrentHashMap<>();
    private final Map<String, Deque<NumberedEvent>> historyByOrder = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong(0);

    public TrackingSseService(MeterRegistry meterRegistry) {
        Gauge.builder("tomato.sse.active_subscribers", this, TrackingSseService::activeSubscriberCount)
                .description("Currently open SSE tracking connections")
                .register(meterRegistry);
    }

    public SseEmitter subscribe(UUID orderId, TrackingEvent initialSnapshot) {
        return subscribe(orderId, initialSnapshot, null);
    }

    public SseEmitter subscribe(UUID orderId, TrackingEvent initialSnapshot, String lastEventId) {
        String key = orderId.toString();
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        emittersByOrder.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(emitter);

        Runnable cleanup = () -> removeEmitter(key, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        // Replay missed events if client supplies Last-Event-ID
        long afterId = parseEventId(lastEventId);
        boolean replayed = false;
        if (afterId >= 0) {
            Deque<NumberedEvent> ring = historyByOrder.get(key);
            if (ring != null) {
                for (NumberedEvent item : ring) {
                    if (item.id() > afterId) {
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
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            if (!sendSafely(emitter, "tracking", String.valueOf(id), event)) {
                removeEmitter(event.orderId(), emitter);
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

    public int activeSubscriberCount() {
        return emittersByOrder.values().stream().mapToInt(List::size).sum();
    }

    private long recordAndGetId(String orderId, TrackingEvent event) {
        long id = sequence.incrementAndGet();
        Deque<NumberedEvent> ring = historyByOrder.computeIfAbsent(orderId, k -> new ConcurrentLinkedDeque<>());
        ring.addLast(new NumberedEvent(id, event));
        while (ring.size() > MAX_REPLAY_PER_ORDER) {
            ring.pollFirst();
        }
        return id;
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

    private record NumberedEvent(long id, TrackingEvent event) {}
}

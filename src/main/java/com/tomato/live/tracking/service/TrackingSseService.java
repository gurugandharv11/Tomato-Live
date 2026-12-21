package com.tomato.live.tracking.service;

import com.tomato.live.tracking.dto.TrackingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Manages live SSE subscriptions per order with zero per-subscriber polling of PostgreSQL.
 */
@Service
public class TrackingSseService {

    private static final Logger log = LoggerFactory.getLogger(TrackingSseService.class);
    private static final long SSE_TIMEOUT_MS = 30 * 60 * 1000L; // 30 minutes

    private final Map<String, List<SseEmitter>> emittersByOrder = new ConcurrentHashMap<>();

    public SseEmitter subscribe(UUID orderId, TrackingEvent initialSnapshot) {
        String key = orderId.toString();
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        emittersByOrder.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(emitter);

        Runnable cleanup = () -> removeEmitter(key, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        if (initialSnapshot != null) {
            try {
                emitter.send(SseEmitter.event()
                        .name("tracking")
                        .data(initialSnapshot));
            } catch (IOException ex) {
                log.debug("Initial SSE send failed for order {}: {}", key, ex.getMessage());
                cleanup.run();
            }
        }
        return emitter;
    }

    public void broadcastLocal(TrackingEvent event) {
        List<SseEmitter> list = emittersByOrder.get(event.orderId());
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event()
                        .name("tracking")
                        .data(event));
            } catch (IOException | IllegalStateException ex) {
                removeEmitter(event.orderId(), emitter);
            }
        }
    }

    public int activeSubscriberCount() {
        return emittersByOrder.values().stream().mapToInt(List::size).sum();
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
}

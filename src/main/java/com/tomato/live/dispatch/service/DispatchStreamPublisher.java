package com.tomato.live.dispatch.service;

import java.util.UUID;

public interface DispatchStreamPublisher {
    void publishOrderReady(UUID orderId, UUID dispatchEventId);
}

package com.tomato.live.tracking.service;

import com.tomato.live.tracking.dto.TrackingEvent;

public interface TrackingEventBus {
    void publish(TrackingEvent event);
}

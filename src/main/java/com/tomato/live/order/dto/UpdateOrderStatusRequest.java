package com.tomato.live.order.dto;

import com.tomato.live.order.entity.OrderStatus;
import jakarta.validation.constraints.NotNull;

public record UpdateOrderStatusRequest(
        @NotNull(message = "status is required")
        OrderStatus status,
        String reason
) {}

package com.tomato.live.order.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record OrderResponse(
        String id,
        String status,
        BigDecimal total,
        String paymentStatus,
        String customerId,
        String restaurantId,
        String assignedRiderId,
        String deliveryAddress,
        Double deliveryLat,
        Double deliveryLng,
        Instant placedAt,
        Instant acceptedAt,
        Instant readyAt,
        Instant pickedUpAt,
        Instant deliveredAt,
        List<OrderItemView> items
) {
    public record OrderItemView(
            String menuItemId,
            String itemName,
            BigDecimal unitPrice,
            int quantity,
            BigDecimal lineTotal
    ) {}
}

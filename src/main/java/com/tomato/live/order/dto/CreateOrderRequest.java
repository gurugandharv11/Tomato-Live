package com.tomato.live.order.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.util.List;
import java.util.UUID;

public record CreateOrderRequest(
        @NotNull(message = "restaurantId is required")
        @JsonAlias({"restaurant_id", "restaurantId"})
        UUID restaurantId,

        @NotEmpty(message = "At least one order item is required")
        @Valid
        List<OrderItemRequest> items,

        @JsonAlias({"delivery_address", "deliveryAddress"})
        String deliveryAddress,

        @DecimalMin("-90.0") @DecimalMax("90.0")
        @JsonAlias({"delivery_lat", "deliveryLat"})
        Double deliveryLat,

        @DecimalMin("-180.0") @DecimalMax("180.0")
        @JsonAlias({"delivery_lng", "deliveryLng"})
        Double deliveryLng,

        String notes
) {
    public record OrderItemRequest(
            @JsonAlias({"menu_item_id", "menuItemId", "item_id", "itemId"})
            UUID menuItemId,

            @JsonAlias({"name", "item_name", "itemName"})
            String name,

            @NotNull(message = "quantity is required")
            @Min(value = 1, message = "quantity must be at least 1")
            @Max(value = 50, message = "quantity cannot exceed 50")
            Integer quantity
    ) {}
}

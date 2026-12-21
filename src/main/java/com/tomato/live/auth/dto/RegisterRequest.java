package com.tomato.live.auth.dto;

import com.tomato.live.auth.entity.Role;
import jakarta.validation.constraints.*;

public record RegisterRequest(
        @NotBlank(message = "Email is required")
        @Email(message = "Email must be valid")
        String email,

        @NotBlank(message = "Password is required")
        @Size(min = 6, max = 100, message = "Password must be between 6 and 100 characters")
        String password,

        @NotBlank(message = "Full name is required")
        @Size(max = 160, message = "Full name is too long")
        String fullName,

        @NotNull(message = "Role is required")
        Role role,

        // Optional role-specific fields
        String phone,
        String address,
        @DecimalMin(value = "-90.0") @DecimalMax(value = "90.0")
        Double lat,
        @DecimalMin(value = "-180.0") @DecimalMax(value = "180.0")
        Double lng,
        String restaurantName,
        String cuisineType,
        String vehicleType,
        @Min(1) @Max(10)
        Integer capacity
) {}

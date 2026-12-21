package com.tomato.live.auth.dto;

import com.tomato.live.auth.entity.Role;

import java.util.UUID;

public record AuthResponse(
        String token,
        UUID userId,
        UUID actorId,
        String email,
        String fullName,
        Role role
) {}

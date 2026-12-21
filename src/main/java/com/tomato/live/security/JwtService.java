package com.tomato.live.security;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.config.AppProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

@Service
public class JwtService {

    private final SecretKey signingKey;
    private final long expirationMs;

    public JwtService(AppProperties.Security securityProps) {
        String rawSecret = securityProps.jwtSecret();
        if (rawSecret == null || rawSecret.length() < 32) {
            throw new IllegalStateException("JWT_SECRET must be at least 32 characters long");
        }
        this.signingKey = Keys.hmacShaKeyFor(rawSecret.getBytes(StandardCharsets.UTF_8));
        this.expirationMs = securityProps.jwtExpirationMs();
    }

    public String generateToken(UUID userId, String email, Role role, UUID actorId) {
        Instant now = Instant.now();
        Instant expiry = now.plusMillis(expirationMs);
        var builder = Jwts.builder()
                .subject(userId.toString())
                .claim("email", email)
                .claim("role", role.name())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiry))
                .signWith(signingKey);
        if (actorId != null) {
            builder.claim("actorId", actorId.toString());
        }
        return builder.compact();
    }

    public Optional<UserPrincipal> parseToken(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(signingKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            UUID userId = UUID.fromString(claims.getSubject());
            String email = claims.get("email", String.class);
            Role role = Role.valueOf(claims.get("role", String.class));
            String actorIdStr = claims.get("actorId", String.class);
            UUID actorId = actorIdStr != null ? UUID.fromString(actorIdStr) : null;
            return Optional.of(new UserPrincipal(userId, email, role, actorId));
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}

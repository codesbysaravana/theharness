package com.auth.dto;

import java.time.Instant;
import java.util.UUID;

public record SessionValidationResponse(
        boolean valid,
        UUID userId,
        String email,
        String sid,
        Instant expiresAt,
        String reason
) {
    public static SessionValidationResponse valid(UUID userId, String email, String sid) {
        return new SessionValidationResponse(true, userId, email, sid, null, null);
    }

    public static SessionValidationResponse valid(UUID userId, String email, String sid, Instant expiresAt) {
        return new SessionValidationResponse(true, userId, email, sid, expiresAt, null);
    }

    public static SessionValidationResponse invalid(String reason) {
        return new SessionValidationResponse(false, null, null, null, null, reason);
    }
}

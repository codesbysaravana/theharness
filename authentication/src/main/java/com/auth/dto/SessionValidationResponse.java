package com.auth.dto;

import java.util.UUID;

public record SessionValidationResponse(
        boolean valid,
        UUID userId,
        String email,
        String sid
) {
    public static SessionValidationResponse valid(UUID userId, String email, String sid) {
        return new SessionValidationResponse(true, userId, email, sid);
    }
}


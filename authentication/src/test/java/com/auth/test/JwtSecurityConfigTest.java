package com.auth.test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;

import com.auth.service.JwtService;

public class JwtSecurityConfigTest {

    private static final String OLD_LEAKED_SECRET = "very-secure-and-long-secret-key-for-jwt-generation-minimum-256-bits!";
    private static final String NEW_SECURE_SECRET = "ukTxNEi1pMqaMhzinjA9WhWNLaw7nZVHuOja0oIO5Iu56oqStfOsTE+fHqBwKE/DbxzjQSejQIRUw06l6JHTFQ==";

    @Test
    void testFailFastWhenSecretIsNull() {
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> {
            new JwtService(null, 3600000L);
        });
        assertTrue(ex.getMessage().contains("cannot be null or blank"));
    }

    @Test
    void testFailFastWhenSecretIsBlank() {
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> {
            new JwtService("   ", 3600000L);
        });
        assertTrue(ex.getMessage().contains("cannot be null or blank"));
    }

    @Test
    void testFailFastWhenSecretIsTooShort() {
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> {
            new JwtService("short-secret-under-32-bytes!", 3600000L);
        });
        assertTrue(ex.getMessage().contains("at least 32 bytes"));
    }

    @Test
    void testValidSecretCreatesAndValidatesToken() {
        JwtService jwtService = new JwtService(NEW_SECURE_SECRET, 3600000L);
        String token = jwtService.createToken("test@example.com");

        assertTrue(jwtService.validateToken(token));
        org.junit.jupiter.api.Assertions.assertEquals("test@example.com", jwtService.extractSubject(token));
    }

    @Test
    void testTokensSignedWithOldLeakedKeyAreRejectedByNewService() {
        // Suppose an attacker or old service issued a token using the old leaked key:
        JwtService oldLeakedService = new JwtService(OLD_LEAKED_SECRET, 3600000L);
        String forgedToken = oldLeakedService.createToken("admin@example.com");

        // The service configured with the rotated key MUST reject it:
        JwtService rotatedService = new JwtService(NEW_SECURE_SECRET, 3600000L);
        assertFalse(rotatedService.validateToken(forgedToken),
                "Tokens signed with the old leaked key must be rejected by the rotated service!");
    }
}


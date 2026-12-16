package com.auth.test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.auth.service.PasswordPolicy;

import org.junit.jupiter.api.Test;

class PasswordPolicyTest {

    @Test
    void rejectsThePasswordsThatGotThroughBefore() {
        assertThrows(IllegalArgumentException.class, () -> PasswordPolicy.check("111111"));
        assertThrows(IllegalArgumentException.class, () -> PasswordPolicy.check("123456"));
        assertThrows(IllegalArgumentException.class, () -> PasswordPolicy.check("aaaaaaaaaaaa"));
        assertThrows(IllegalArgumentException.class, () -> PasswordPolicy.check("1234567890123"));
        assertThrows(IllegalArgumentException.class, () -> PasswordPolicy.check("password123"));
        assertThrows(IllegalArgumentException.class, () -> PasswordPolicy.check(""));
        assertThrows(IllegalArgumentException.class, () -> PasswordPolicy.check(null));
    }

    @Test
    void saysWhyWithoutLeakingAnythingAboutTheAccount() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.check("111111"));
        assertTrue(e.getMessage().contains("10 characters"));
    }

    @Test
    void acceptsAReasonablePassword() {
        assertDoesNotThrow(() -> PasswordPolicy.check("Correct-Horse-Battery-9"));
        assertDoesNotThrow(() -> PasswordPolicy.check("sunflower22"));
    }
}

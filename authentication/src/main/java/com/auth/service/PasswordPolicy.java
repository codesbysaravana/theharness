package com.auth.service;

import java.util.Locale;
import java.util.Set;

/**
 * What a password has to be before an account can be made with it. Deliberately short and
 * boring: length, a mix of character types, nothing that is just one character repeated,
 * and a small list of the passwords people actually try first.
 */
public final class PasswordPolicy {

    public static final int MIN_LENGTH = 10;
    public static final int MAX_LENGTH = 200;

    private static final Set<String> COMMON = Set.of(
            "password", "password1", "password12", "password123", "password1234",
            "qwertyuiop", "qwerty1234", "letmein123", "iloveyou12", "admin12345",
            "welcome123", "changeme123", "1234567890", "12345678910", "abcd123456");

    private PasswordPolicy() {}

    /**
     * @throws IllegalArgumentException with a message that is safe to show the user
     */
    public static void check(String password) {
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("Password is required");
        }
        if (password.length() < MIN_LENGTH) {
            throw new IllegalArgumentException("Password must be at least " + MIN_LENGTH + " characters");
        }
        if (password.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("Password must be at most " + MAX_LENGTH + " characters");
        }
        if (password.chars().distinct().count() == 1) {
            throw new IllegalArgumentException("Password cannot be the same character repeated");
        }
        boolean letter = password.chars().anyMatch(Character::isLetter);
        boolean digit = password.chars().anyMatch(Character::isDigit);
        boolean symbol = password.chars().anyMatch(c -> !Character.isLetterOrDigit(c));
        int kinds = (letter ? 1 : 0) + (digit ? 1 : 0) + (symbol ? 1 : 0);
        if (kinds < 2) {
            throw new IllegalArgumentException("Password must mix letters with digits or symbols");
        }
        if (COMMON.contains(password.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("That password is too common");
        }
    }
}

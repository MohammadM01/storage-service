package com.objectstorage.identity;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * Internal password-processing boundary delegating to Spring Security's {@link PasswordEncoder}.
 *
 * Preserves raw passwords verbatim (never trims, lowercases, or modifies characters).
 * Note: Java {@code String} instances are immutable and cannot be reliably wiped from memory;
 * avoid holding raw passwords in long-lived fields, logs, exceptions, or DTOs.
 */
@Component
public class PasswordHasher {

    private final PasswordEncoder passwordEncoder;

    PasswordHasher(PasswordEncoder passwordEncoder) {
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder, "passwordEncoder must not be null");
    }

    /**
     * Encodes a raw password using the configured Argon2id delegating encoder.
     * Rejects null or empty input while preserving leading/trailing whitespace and Unicode.
     */
    public EncodedPassword encode(String rawPassword) {
        if (rawPassword == null || rawPassword.isEmpty()) {
            throw new IllegalArgumentException("rawPassword must not be null or empty");
        }
        String encoded = passwordEncoder.encode(rawPassword);
        return new EncodedPassword(encoded);
    }

    /**
     * Verifies a submitted raw password against a stored {@link EncodedPassword}.
     * Fails closed (returns {@code false}) on null, empty, or malformed inputs.
     */
    public boolean matches(String rawPassword, EncodedPassword encodedPassword) {
        if (rawPassword == null || rawPassword.isEmpty() || encodedPassword == null) {
            return false;
        }
        return matchesRawHash(rawPassword, encodedPassword.value());
    }

    /**
     * Package/internal verification overload allowing tests to verify malformed stored hash strings
     * fail safely without weakening {@link EncodedPassword} construction rules.
     */
    public boolean matchesRawHash(String rawPassword, String storedHash) {
        if (rawPassword == null || rawPassword.isEmpty() || storedHash == null || storedHash.isEmpty()) {
            return false;
        }
        try {
            return passwordEncoder.matches(rawPassword, storedHash);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /**
     * Returns {@code true} when a stored hash uses weaker parameters than the active baseline
     * and should be transparently re-encoded after a successful login.
     */
    public boolean upgradeEncoding(EncodedPassword encodedPassword) {
        Objects.requireNonNull(encodedPassword, "encodedPassword must not be null");
        return passwordEncoder.upgradeEncoding(encodedPassword.value());
    }
}

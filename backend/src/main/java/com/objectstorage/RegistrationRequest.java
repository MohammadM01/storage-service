package com.objectstorage;

import java.util.Objects;

/**
 * Internal application entry point input carrying raw registration credentials prior to hashing.
 *
 * NOT a REST controller DTO yet. {@link #toString()} is redacted so credentials never appear in logs.
 */
public record RegistrationRequest(String email, String rawPassword) {

    public RegistrationRequest {
        Objects.requireNonNull(email, "email must not be null");
        Objects.requireNonNull(rawPassword, "rawPassword must not be null");
        if (rawPassword.isEmpty()) {
            throw new IllegalArgumentException("rawPassword must not be empty");
        }
    }

    @Override
    public String toString() {
        return "RegistrationRequest{email='[REDACTED]', rawPassword=[REDACTED]}";
    }
}

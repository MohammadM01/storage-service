package com.objectstorage;

import com.objectstorage.identity.EncodedPassword;

import java.util.Objects;

/**
 * Internal application-layer command for atomic user + quota registration.
 *
 * Must NOT be exposed directly as a REST request body.
 * {@link #toString()} is redacted so encoded password material is never logged.
 */
public record RegistrationCommand(String email, EncodedPassword encodedPassword) {

    public RegistrationCommand {
        Objects.requireNonNull(email, "email must not be null");
        Objects.requireNonNull(encodedPassword, "encodedPassword must not be null");
    }

    @Override
    public String toString() {
        return "RegistrationCommand{email='[REDACTED]', encodedPassword=[REDACTED]}";
    }
}

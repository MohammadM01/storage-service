package com.objectstorage.identity;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Explicit value wrapper for an already-encoded Argon2id password hash produced by
 * {@link PasswordHasher} (or a properly formatted synthetic hash in persistence tests).
 *
 * Rejects blank strings and arbitrary unencoded values so plaintext passwords cannot
 * accidentally pass into registration persistence.
 * {@link #toString()} is redacted so logs and diagnostics never expose hash material.
 */
public record EncodedPassword(String value) {

    // Matches Spring Security DelegatingPasswordEncoder format with Argon2id PHC string:
    // {argon2}$argon2id$v=<ver>$m=<kib>,t=<iters>,p=<parallelism>$<salt>$<hash>
    private static final Pattern DELEGATED_ARGON2ID_PATTERN =
            Pattern.compile("^\\{argon2\\}\\$argon2id\\$v=\\d+\\$m=\\d+,t=\\d+,p=\\d+\\$[^\\s$]+\\$[^\\s$]+$");

    public EncodedPassword {
        Objects.requireNonNull(value, "encodedPassword must not be null");
        if (value.trim().isEmpty()) {
            throw new IllegalArgumentException("encodedPassword must not be blank");
        }
        if (value.length() > UserEntity.MAX_PASSWORD_HASH_LENGTH) {
            throw new IllegalArgumentException(
                    "encodedPassword length must not exceed " + UserEntity.MAX_PASSWORD_HASH_LENGTH);
        }
        if (!DELEGATED_ARGON2ID_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "encodedPassword must be a valid delegated Argon2id encoded hash");
        }
    }

    @Override
    public String toString() {
        return "EncodedPassword[REDACTED]";
    }
}

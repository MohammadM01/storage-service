package com.objectstorage.identity;

/**
 * Thrown when PostgreSQL rejects user creation due to a duplicate normalized email
 * ({@code SQLSTATE 23505}, constraint {@code uq_users_email}).
 *
 * Message intentionally omits the email address to avoid leaking account existence in logs.
 */
public class DuplicateEmailException extends RuntimeException {

    public DuplicateEmailException(Throwable cause) {
        super("An account with the specified email already exists", cause);
    }
}

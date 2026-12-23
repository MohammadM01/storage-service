package com.objectstorage;

import com.objectstorage.identity.EncodedPassword;
import com.objectstorage.identity.PasswordHasher;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * Non-transactional application entry point for internal user registration.
 *
 * Executes CPU- and memory-intensive Argon2id hashing OUTSIDE any database transaction so no
 * JDBC connection or row lock is held during hashing, then delegates atomic persistence to
 * {@link RegistrationCoordinator}. No HTTP registration endpoint is exposed in this stage.
 */
@Service
public class RegistrationService {

    private final PasswordHasher passwordHasher;
    private final RegistrationCoordinator registrationCoordinator;

    public RegistrationService(PasswordHasher passwordHasher,
                               RegistrationCoordinator registrationCoordinator) {
        this.passwordHasher = Objects.requireNonNull(passwordHasher, "passwordHasher must not be null");
        this.registrationCoordinator = Objects.requireNonNull(
                registrationCoordinator, "registrationCoordinator must not be null");
    }

    public RegistrationResult register(RegistrationRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        EncodedPassword encodedPassword = passwordHasher.encode(request.rawPassword());
        RegistrationCommand command = new RegistrationCommand(request.email(), encodedPassword);
        return registrationCoordinator.register(command);
    }
}

package com.objectstorage;

import com.objectstorage.identity.EmailVerificationService;
import com.objectstorage.identity.EncodedPassword;
import com.objectstorage.identity.PasswordHasher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * Non-transactional application entry point for user registration.
 *
 * Executes Argon2id hashing and SMTP verification email delivery strictly OUTSIDE
 * database transactions so no JDBC connection or row lock is held during slow work.
 */
@Service
public class RegistrationService {

    private final PasswordHasher passwordHasher;
    private final RegistrationCoordinator registrationCoordinator;
    private final EmailVerificationService emailVerificationService;

    public RegistrationService(PasswordHasher passwordHasher,
                               RegistrationCoordinator registrationCoordinator) {
        this(passwordHasher, registrationCoordinator, null);
    }

    @Autowired
    public RegistrationService(PasswordHasher passwordHasher,
                               RegistrationCoordinator registrationCoordinator,
                               EmailVerificationService emailVerificationService) {
        this.passwordHasher = Objects.requireNonNull(passwordHasher, "passwordHasher must not be null");
        this.registrationCoordinator = Objects.requireNonNull(
                registrationCoordinator, "registrationCoordinator must not be null");
        this.emailVerificationService = emailVerificationService;
    }

    /**
     * Passwordless email-first registration flow used when email verification is required.
     * - New email: creates account with unusable password sentinel, default quota, and hashed token,
     *   then sends SMTP verification link strictly outside the DB transaction.
     * - Existing unverified email: re-issues a fresh verification/claim token (respecting cooldown
     *   and hourly limits) without resetting role or approval state.
     * - Existing verified email: no-op (never overwrites or notifies established accounts).
     */
    public RegistrationResult registerPendingVerification(String rawEmail) {
        Objects.requireNonNull(rawEmail, "rawEmail must not be null");
        var commitOpt = registrationCoordinator.registerPendingEmailVerificationIfAbsent(rawEmail);
        if (commitOpt.isEmpty()) {
            boolean reissued = emailVerificationService != null
                    && emailVerificationService.reissueForExistingUnverifiedEmail(rawEmail);
            return new RegistrationResult(null, rawEmail, "PENDING", "PENDING", false, reissued, 0L, null);
        }
        RegistrationCoordinator.RegistrationCommit commit = commitOpt.get();
        boolean emailSent = false;
        if (commit.rawVerificationToken() != null && emailVerificationService != null) {
            emailSent = emailVerificationService.sendVerificationEmailSafely(
                    commit.result().email(), commit.rawVerificationToken());
        }
        RegistrationResult r = commit.result();
        return new RegistrationResult(
                r.userId(), r.email(), r.accountStatus(), r.approvalStatus(),
                false, emailSent, r.maxQuotaBytes(), r.createdAt());
    }

    public RegistrationResult register(RegistrationRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        EncodedPassword encodedPassword = passwordHasher.encode(request.rawPassword());
        RegistrationCommand command = new RegistrationCommand(request.email(), encodedPassword);
        RegistrationCoordinator.RegistrationCommit commit =
                registrationCoordinator.registerWithVerificationToken(command);

        boolean emailSent = false;
        if (commit.rawVerificationToken() != null && emailVerificationService != null) {
            emailSent = emailVerificationService.sendVerificationEmailSafely(
                    commit.result().email(), commit.rawVerificationToken());
        }
        RegistrationResult r = commit.result();
        return new RegistrationResult(
                r.userId(),
                r.email(),
                r.accountStatus(),
                r.approvalStatus(),
                r.emailVerified(),
                emailSent,
                r.maxQuotaBytes(),
                r.createdAt()
        );
    }
}

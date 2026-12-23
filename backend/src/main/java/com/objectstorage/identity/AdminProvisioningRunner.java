package com.objectstorage.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Objects;

/**
 * One-time, operator-controlled administrator provisioning hook.
 *
 * Disabled by default. To promote ONE pre-existing ACTIVE account locally, launch the backend
 * once with {@code ADMIN_BOOTSTRAP_EMAIL=<existing-account-email>} in the process environment
 * (never stored in source control). Never creates accounts, never hardcodes credentials,
 * and never promotes the first registered user automatically.
 */
@Component
class AdminProvisioningRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminProvisioningRunner.class);

    private final UserRepository userRepository;
    private final Clock clock;
    private final String bootstrapEmail;
    private final boolean emailVerificationRequired;

    AdminProvisioningRunner(UserRepository userRepository,
                            Clock clock,
                            @Value("${app.admin.bootstrap-email:}") String bootstrapEmail,
                            @Value("${app.email-verification.required:true}") boolean emailVerificationRequired) {
        this.userRepository = Objects.requireNonNull(userRepository);
        this.clock = Objects.requireNonNull(clock);
        this.bootstrapEmail = bootstrapEmail != null ? bootstrapEmail.trim() : "";
        this.emailVerificationRequired = emailVerificationRequired;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (bootstrapEmail.isEmpty()) {
            return;
        }
        String normalized;
        try {
            normalized = UserEntity.normalizeEmail(bootstrapEmail);
        } catch (IllegalArgumentException ex) {
            log.warn("Admin bootstrap skipped: configured email format is invalid.");
            return;
        }

        var opt = userRepository.findByEmail(normalized);
        if (opt.isEmpty()) {
            log.warn("Admin bootstrap skipped: no matching account found. Register the account first.");
            return;
        }

        UserEntity user = opt.get();
        if (user.getAccountStatus() != AccountStatus.ACTIVE) {
            log.warn("Admin bootstrap skipped: target account is not ACTIVE (userId={}).", user.getUserId());
            return;
        }
        if (user.getApprovalStatus() != ApprovalStatus.APPROVED) {
            log.warn("Admin bootstrap skipped: target account is not APPROVED (userId={}, approvalStatus={}).",
                    user.getUserId(), user.getApprovalStatus());
            return;
        }
        if (user.getRole() == UserRole.ADMIN) {
            log.info("Admin bootstrap no-op: account already has ADMIN role (userId={}).", user.getUserId());
            return;
        }
        if (emailVerificationRequired && !user.isEmailVerified()) {
            log.warn("Admin bootstrap skipped: target account email is not verified (userId={}). "
                    + "Verify email ownership first; never auto-verified during bootstrap.", user.getUserId());
            return;
        }

        user.promoteToAdmin(clock.instant());
        userRepository.saveAndFlush(user);
        log.info("Admin bootstrap complete: granted ADMIN role to userId={}. Remove ADMIN_BOOTSTRAP_EMAIL after use.",
                user.getUserId());
    }
}

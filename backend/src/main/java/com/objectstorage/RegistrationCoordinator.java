package com.objectstorage;

import com.objectstorage.identity.ApprovalStatus;
import com.objectstorage.identity.AuthService;
import com.objectstorage.identity.EmailVerificationService;
import com.objectstorage.identity.RegisteredUser;
import com.objectstorage.quota.QuotaService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Optional;

/**
 * Root application-layer orchestrator preserving the mandatory 1:1 invariant between
 * {@code users} and {@code storage_quotas} inside a single local PostgreSQL transaction.
 *
 * When email verification is enabled, also persists the initial hashed verification token
 * atomically in the same transaction; SMTP delivery executes strictly outside the transaction
 * inside {@link RegistrationService}.
 */
@Service
public class RegistrationCoordinator {

    private final AuthService authService;
    private final QuotaService quotaService;
    private final EmailVerificationService emailVerificationService;
    private final boolean approvalRequired;

    public RegistrationCoordinator(AuthService authService, QuotaService quotaService) {
        this(authService, quotaService, null, false);
    }

    public RegistrationCoordinator(AuthService authService,
                                   QuotaService quotaService,
                                   boolean approvalRequired) {
        this(authService, quotaService, null, approvalRequired);
    }

    @Autowired
    public RegistrationCoordinator(AuthService authService,
                                   QuotaService quotaService,
                                   EmailVerificationService emailVerificationService,
                                   @Value("${app.registration.approval-required:false}") boolean approvalRequired) {
        this.authService = Objects.requireNonNull(authService, "authService must not be null");
        this.quotaService = Objects.requireNonNull(quotaService, "quotaService must not be null");
        this.emailVerificationService = emailVerificationService;
        this.approvalRequired = approvalRequired;
    }

    public record RegistrationCommit(RegistrationResult result, String rawVerificationToken) {
        @Override
        public String toString() {
            return "RegistrationCommit{userId=" + result.userId() + ", rawVerificationToken=[REDACTED]}";
        }
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public RegistrationResult register(RegistrationCommand command) {
        return registerWithVerificationToken(command).result();
    }

    /**
     * Atomically creates an unverified {@code ACTIVE} user with an unusable password sentinel
     * (no usable password until mailbox ownership is proven), default storage quota, and hashed
     * initial email verification token.
     */
    /**
     * Concurrency-safe, log-clean variant using {@code ON CONFLICT (email) DO NOTHING}.
     * Returns {@link Optional#empty()} if the email already exists without throwing or logging
     * constraint violations containing the user's email address.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public Optional<RegistrationCommit> registerPendingEmailVerificationIfAbsent(String rawEmail) {
        Objects.requireNonNull(rawEmail, "rawEmail must not be null");
        ApprovalStatus initialApproval = approvalRequired
                ? ApprovalStatus.PENDING_APPROVAL
                : ApprovalStatus.APPROVED;
        Optional<RegisteredUser> created = authService.createPendingVerificationUserIfAbsent(rawEmail, initialApproval);
        if (created.isEmpty()) {
            return Optional.empty();
        }
        RegisteredUser user = created.get();
        long maxQuotaBytes = quotaService.initializeDefaultQuota(user.userId());

        String rawToken = null;
        if (emailVerificationService != null && emailVerificationService.isVerificationEnabled()) {
            rawToken = emailVerificationService.issueInitialToken(user.userId()).rawToken();
        }

        RegistrationResult result = new RegistrationResult(
                user.userId(),
                user.email(),
                user.accountStatus(),
                user.approvalStatus(),
                false,
                false,
                maxQuotaBytes,
                user.createdAt()
        );
        return Optional.of(new RegistrationCommit(result, rawToken));
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public RegistrationCommit registerPendingEmailVerification(String rawEmail) {
        Objects.requireNonNull(rawEmail, "rawEmail must not be null");
        ApprovalStatus initialApproval = approvalRequired
                ? ApprovalStatus.PENDING_APPROVAL
                : ApprovalStatus.APPROVED;
        RegisteredUser user = authService.createPendingVerificationUser(rawEmail, initialApproval);
        long maxQuotaBytes = quotaService.initializeDefaultQuota(user.userId());

        String rawToken = null;
        if (emailVerificationService != null && emailVerificationService.isVerificationEnabled()) {
            rawToken = emailVerificationService.issueInitialToken(user.userId()).rawToken();
        }

        RegistrationResult result = new RegistrationResult(
                user.userId(),
                user.email(),
                user.accountStatus(),
                user.approvalStatus(),
                false,
                false,
                maxQuotaBytes,
                user.createdAt()
        );
        return new RegistrationCommit(result, rawToken);
    }

    /**
     * Atomically creates an {@code ACTIVE} user (with server-assigned {@link ApprovalStatus}
     * and {@code USER} role), initializes their default storage quota, and stores the hashed
     * initial email verification token when enabled.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public RegistrationCommit registerWithVerificationToken(RegistrationCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        ApprovalStatus initialApproval = approvalRequired
                ? ApprovalStatus.PENDING_APPROVAL
                : ApprovalStatus.APPROVED;
        RegisteredUser user = authService.createUser(command.email(), command.encodedPassword(), initialApproval);
        long maxQuotaBytes = quotaService.initializeDefaultQuota(user.userId());

        String rawToken = null;
        if (emailVerificationService != null && emailVerificationService.isVerificationEnabled()) {
            rawToken = emailVerificationService.issueInitialToken(user.userId()).rawToken();
        }

        RegistrationResult result = new RegistrationResult(
                user.userId(),
                user.email(),
                user.accountStatus(),
                user.approvalStatus(),
                user.emailVerified(),
                false,
                maxQuotaBytes,
                user.createdAt()
        );
        return new RegistrationCommit(result, rawToken);
    }
}

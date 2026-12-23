package com.objectstorage;

import com.objectstorage.identity.ApprovalStatus;
import com.objectstorage.identity.AuthService;
import com.objectstorage.identity.RegisteredUser;
import com.objectstorage.quota.QuotaService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;

/**
 * Root application-layer orchestrator preserving the mandatory 1:1 invariant between
 * {@code users} and {@code storage_quotas} inside a single local PostgreSQL transaction.
 *
 * Sits in the root package ({@code com.objectstorage}) so {@code identity} and {@code quota}
 * remain decoupled with zero circular dependencies.
 */
@Service
public class RegistrationCoordinator {

    private final AuthService authService;
    private final QuotaService quotaService;
    private final boolean approvalRequired;

    public RegistrationCoordinator(AuthService authService, QuotaService quotaService) {
        this(authService, quotaService, false);
    }

    @Autowired
    public RegistrationCoordinator(AuthService authService,
                                   QuotaService quotaService,
                                   @Value("${app.registration.approval-required:false}") boolean approvalRequired) {
        this.authService = Objects.requireNonNull(authService, "authService must not be null");
        this.quotaService = Objects.requireNonNull(quotaService, "quotaService must not be null");
        this.approvalRequired = approvalRequired;
    }

    /**
     * Atomically creates an {@code ACTIVE} user (with server-assigned {@link ApprovalStatus}
     * and {@code USER} role) and initializes their default storage quota.
     * Both writes participate in this single {@code REQUIRED} transaction; neither uses
     * {@code REQUIRES_NEW}. Any unchecked failure rolls back both database writes together.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public RegistrationResult register(RegistrationCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        ApprovalStatus initialApproval = approvalRequired
                ? ApprovalStatus.PENDING_APPROVAL
                : ApprovalStatus.APPROVED;
        RegisteredUser user = authService.createUser(command.email(), command.encodedPassword(), initialApproval);
        long maxQuotaBytes = quotaService.initializeDefaultQuota(user.userId());
        return new RegistrationResult(
                user.userId(),
                user.email(),
                user.accountStatus(),
                user.approvalStatus(),
                maxQuotaBytes,
                user.createdAt()
        );
    }
}

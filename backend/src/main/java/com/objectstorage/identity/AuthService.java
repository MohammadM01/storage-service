package com.objectstorage.identity;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Minimal identity application service for internal user persistence.
 *
 * Authentication (login/logout/Argon2id hashing) is not implemented yet.
 * {@link #createUser} requires an active outer transaction ({@code MANDATORY}) so callers
 * cannot accidentally persist a user without its mandatory 1:1 storage quota record.
 */
@Service
public class AuthService {

    private static final String PG_UNIQUE_VIOLATION = "23505";
    private static final String USERS_EMAIL_UNIQUE_CONSTRAINT = "uq_users_email";

    private final UserRepository userRepository;
    private final Clock clock;

    AuthService(UserRepository userRepository, Clock clock) {
        this.userRepository = Objects.requireNonNull(userRepository, "userRepository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Persists a new {@code ACTIVE} user inside an existing transaction and flushes immediately
     * so {@code uq_users_email} conflicts fail fast before quota initialization runs.
     *
     * Note on flush cost: registration is low-volume compared to file I/O; one intentional flush
     * adds a small round-trip in exchange for clear fail-fast duplicate-email translation inside
     * the identity module. Unrelated integrity violations are rethrown untouched.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public RegisteredUser createUser(String rawEmail, EncodedPassword encodedPassword) {
        return createUser(rawEmail, encodedPassword, ApprovalStatus.APPROVED);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public RegisteredUser createUser(String rawEmail,
                                     EncodedPassword encodedPassword,
                                     ApprovalStatus initialApprovalStatus) {
        Objects.requireNonNull(encodedPassword, "encodedPassword must not be null");
        Objects.requireNonNull(initialApprovalStatus, "initialApprovalStatus must not be null");
        UserEntity user = UserEntity.createActive(
                rawEmail, encodedPassword.value(), initialApprovalStatus, clock.instant());
        try {
            UserEntity saved = userRepository.saveAndFlush(user);
            return new RegisteredUser(
                    saved.getUserId(),
                    saved.getEmail(),
                    saved.getAccountStatus().name(),
                    saved.getApprovalStatus().name(),
                    saved.getRole().name(),
                    saved.getCreatedAt()
            );
        } catch (DataIntegrityViolationException ex) {
            if (isDuplicateEmailViolation(ex)) {
                throw new DuplicateEmailException(ex);
            }
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public boolean isUserActive(UUID userId) {
        Objects.requireNonNull(userId, "userId must not be null");
        return userRepository.findSessionStateByUserId(userId)
                .map(SessionUserState::isFullyActive)
                .orElse(false);
    }

    @Transactional(readOnly = true)
    public Optional<UserRole> findActiveRole(UUID userId) {
        Objects.requireNonNull(userId, "userId must not be null");
        return userRepository.findActiveRoleByUserId(userId);
    }

    @Transactional(readOnly = true)
    public Optional<SessionUserState> findSessionUserState(UUID userId) {
        Objects.requireNonNull(userId, "userId must not be null");
        return userRepository.findSessionStateByUserId(userId);
    }

    @Transactional(readOnly = true)
    public long countPendingApprovals() {
        return userRepository.countByApprovalStatus(ApprovalStatus.PENDING_APPROVAL);
    }

    @Transactional(readOnly = true)
    public Optional<RegisteredUser> findActiveUserSummary(UUID userId) {
        Objects.requireNonNull(userId, "userId must not be null");
        return userRepository.findById(userId)
                .filter(u -> u.getAccountStatus() == AccountStatus.ACTIVE
                        && u.getApprovalStatus() == ApprovalStatus.APPROVED)
                .map(this::toRegisteredUser);
    }

    /**
     * Returns summary for an authenticated session belonging to either an APPROVED or
     * PENDING_APPROVAL active account (never REJECTED, SUSPENDED, DISABLED, or PURGED).
     */
    @Transactional(readOnly = true)
    public Optional<RegisteredUser> findSessionUserSummary(UUID userId) {
        Objects.requireNonNull(userId, "userId must not be null");
        return userRepository.findById(userId)
                .filter(u -> u.getAccountStatus() == AccountStatus.ACTIVE
                        && (u.getApprovalStatus() == ApprovalStatus.APPROVED
                                || u.getApprovalStatus() == ApprovalStatus.PENDING_APPROVAL))
                .map(this::toRegisteredUser);
    }

    private RegisteredUser toRegisteredUser(UserEntity u) {
        return new RegisteredUser(
                u.getUserId(),
                u.getEmail(),
                u.getAccountStatus().name(),
                u.getApprovalStatus().name(),
                u.getRole().name(),
                u.getCreatedAt());
    }

    private static boolean isDuplicateEmailViolation(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof ConstraintViolationException cve
                    && PG_UNIQUE_VIOLATION.equals(cve.getSQLState())
                    && USERS_EMAIL_UNIQUE_CONSTRAINT.equals(cve.getConstraintName())) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }
}

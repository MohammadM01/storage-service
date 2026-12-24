package com.objectstorage.identity;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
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
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    AuthService(UserRepository userRepository, JdbcTemplate jdbcTemplate, Clock clock) {
        this.userRepository = Objects.requireNonNull(userRepository, "userRepository must not be null");
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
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

    /**
     * Atomically inserts an unverified user with an unusable password sentinel using
     * {@code ON CONFLICT (email) DO NOTHING} so duplicate/concurrent registrations preserve
     * {@code uq_users_email} without throwing exceptions or logging emails in Hibernate/PostgreSQL.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<RegisteredUser> createPendingVerificationUserIfAbsent(String rawEmail,
                                                                          ApprovalStatus initialApprovalStatus) {
        Objects.requireNonNull(initialApprovalStatus, "initialApprovalStatus must not be null");
        String normalizedEmail = UserEntity.normalizeEmail(rawEmail);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        UUID userId = UUID.randomUUID();
        Timestamp ts = Timestamp.from(now);
        Timestamp approvalUpdatedAt = initialApprovalStatus == ApprovalStatus.PENDING_APPROVAL ? ts : null;

        List<UUID> inserted = jdbcTemplate.query("""
                INSERT INTO users (
                    user_id, email, password_hash, account_status, role,
                    approval_status, approval_updated_at, email_verified, email_verified_at,
                    created_at, updated_at
                )
                VALUES (?, ?, ?, 'ACTIVE', 'USER', ?, ?, FALSE, NULL, ?, ?)
                ON CONFLICT (email) DO NOTHING
                RETURNING user_id
                """,
                (rs, i) -> rs.getObject(1, UUID.class),
                userId,
                normalizedEmail,
                UserEntity.UNSET_PASSWORD_HASH,
                initialApprovalStatus.name(),
                approvalUpdatedAt,
                ts,
                ts);

        if (inserted.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new RegisteredUser(
                userId,
                normalizedEmail,
                AccountStatus.ACTIVE.name(),
                initialApprovalStatus.name(),
                UserRole.USER.name(),
                false,
                null,
                now));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public RegisteredUser createPendingVerificationUser(String rawEmail,
                                                        ApprovalStatus initialApprovalStatus) {
        Objects.requireNonNull(initialApprovalStatus, "initialApprovalStatus must not be null");
        UserEntity user = UserEntity.createPendingEmailVerification(
                rawEmail, initialApprovalStatus, clock.instant());
        try {
            UserEntity saved = userRepository.saveAndFlush(user);
            return new RegisteredUser(
                    saved.getUserId(),
                    saved.getEmail(),
                    saved.getAccountStatus().name(),
                    saved.getApprovalStatus().name(),
                    saved.getRole().name(),
                    saved.isEmailVerified(),
                    saved.getEmailVerifiedAt(),
                    saved.getCreatedAt()
            );
        } catch (DataIntegrityViolationException ex) {
            if (isDuplicateEmailViolation(ex)) {
                throw new DuplicateEmailException(ex);
            }
            throw ex;
        }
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
                    saved.isEmailVerified(),
                    saved.getEmailVerifiedAt(),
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
        // Reuse the live state already fetched for this exact HTTP request by SessionValidationFilter
        // (zero cross-request caching — revocation and suspension still apply immediately on the next request).
        var attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes sra) {
            var req = sra.getRequest();
            Object owner = req.getAttribute(SessionValidationFilter.REQUEST_USER_STATE_OWNER_ATTR);
            Object cached = req.getAttribute(SessionValidationFilter.REQUEST_USER_STATE_ATTR);
            if (userId.equals(owner) && cached instanceof SessionUserState state) {
                return state.isFullyActive();
            }
        }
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
                u.isEmailVerified(),
                u.getEmailVerifiedAt(),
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

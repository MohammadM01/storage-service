package com.objectstorage.identity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.hibernate.Hibernate;
import org.hibernate.proxy.HibernateProxy;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * JPA entity mapped to {@code users} (source of truth: V1__init_identity_and_quota.sql).
 *
 * Uses application-generated UUIDv4 identifiers and implements {@link Persistable}
 * so Spring Data {@code save()} executes {@code persist()} directly on new entities
 * without issuing a wasted SELECT-before-INSERT query.
 *
 * Package-private to keep JPA entities encapsulated inside the {@code identity} module.
 */
@Entity
@Table(name = "users")
class UserEntity implements Persistable<UUID> {

    static final int MIN_EMAIL_LENGTH = 3;
    static final int MAX_EMAIL_LENGTH = 320;
    static final int MAX_PASSWORD_HASH_LENGTH = 512;
    /**
     * Non-prefixed sentinel stored before email ownership is proven.
     * DelegatingPasswordEncoder fails closed on any unprefixed value, so no password can authenticate.
     */
    static final String UNSET_PASSWORD_HASH = "!UNSET!";

    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "email", nullable = false, length = MAX_EMAIL_LENGTH)
    private String email;

    @Column(name = "password_hash", nullable = false, length = MAX_PASSWORD_HASH_LENGTH)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(name = "account_status", nullable = false)
    private AccountStatus accountStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false)
    private UserRole role;

    @Enumerated(EnumType.STRING)
    @Column(name = "approval_status", nullable = false)
    private ApprovalStatus approvalStatus;

    @Column(name = "approval_updated_at")
    private Instant approvalUpdatedAt;

    @Column(name = "email_verified", nullable = false)
    private boolean emailVerified;

    @Column(name = "email_verified_at")
    private Instant emailVerifiedAt;

    @Column(name = "disabled_at")
    private Instant disabledAt;

    @Column(name = "purge_after")
    private Instant purgeAfter;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    // Not persisted; tracks whether Spring Data save() should call persist() vs merge().
    @Transient
    private boolean isNew = true;

    protected UserEntity() {
        // Required by JPA specification for reflective instantiation and proxies.
    }

    private UserEntity(UUID userId, String email, String passwordHash, ApprovalStatus approvalStatus, Instant createdAt) {
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.email = email;
        this.passwordHash = passwordHash;
        this.accountStatus = AccountStatus.ACTIVE;
        this.role = UserRole.USER;
        this.approvalStatus = Objects.requireNonNull(approvalStatus, "approvalStatus must not be null");
        this.approvalUpdatedAt = approvalStatus == ApprovalStatus.PENDING_APPROVAL ? createdAt : null;
        this.emailVerified = false;
        this.emailVerifiedAt = null;
        this.disabledAt = null;
        this.purgeAfter = null;
        this.createdAt = createdAt;
        this.updatedAt = createdAt;
        this.isNew = true;
    }

    /**
     * Creates a valid new {@link AccountStatus#ACTIVE} user with an application-generated UUIDv4.
     * Defaults to {@link ApprovalStatus#APPROVED} for backward compatibility.
     */
    static UserEntity createActive(String rawEmail, String encodedPasswordHash, Instant createdAt) {
        return createActive(rawEmail, encodedPasswordHash, ApprovalStatus.APPROVED, createdAt);
    }

    /**
     * Creates a valid new {@link AccountStatus#ACTIVE} user with the specified initial approval state.
     * Always assigns {@link UserRole#USER} — public registration can never escalate role.
     */
    static UserEntity createActive(String rawEmail,
                                   String encodedPasswordHash,
                                   ApprovalStatus initialApprovalStatus,
                                   Instant createdAt) {
        String normalizedEmail = normalizeEmail(rawEmail);
        String validHash = validatePasswordHash(encodedPasswordHash);
        Instant ts = truncateToMicros(createdAt, "createdAt");
        return new UserEntity(UUID.randomUUID(), normalizedEmail, validHash, initialApprovalStatus, ts);
    }

    /**
     * Creates a new unverified account with an unusable password sentinel until the mailbox
     * owner proves email ownership and establishes their password via verification token.
     */
    static UserEntity createPendingEmailVerification(String rawEmail,
                                                     ApprovalStatus initialApprovalStatus,
                                                     Instant createdAt) {
        String normalizedEmail = normalizeEmail(rawEmail);
        Instant ts = truncateToMicros(createdAt, "createdAt");
        return new UserEntity(UUID.randomUUID(), normalizedEmail, UNSET_PASSWORD_HASH, initialApprovalStatus, ts);
    }

    static String normalizeEmail(String rawEmail) {
        if (rawEmail == null) {
            throw new IllegalArgumentException("email must not be null");
        }
        String normalized = rawEmail.trim().toLowerCase(Locale.ROOT);
        int len = normalized.length();
        if (len < MIN_EMAIL_LENGTH || len > MAX_EMAIL_LENGTH) {
            throw new IllegalArgumentException(
                    "email length must be between " + MIN_EMAIL_LENGTH + " and " + MAX_EMAIL_LENGTH);
        }
        return normalized;
    }

    private static String validatePasswordHash(String encodedPasswordHash) {
        if (encodedPasswordHash == null || encodedPasswordHash.trim().isEmpty()) {
            throw new IllegalArgumentException("passwordHash must not be blank");
        }
        if (encodedPasswordHash.length() > MAX_PASSWORD_HASH_LENGTH) {
            throw new IllegalArgumentException(
                    "passwordHash length must not exceed " + MAX_PASSWORD_HASH_LENGTH);
        }
        return encodedPasswordHash;
    }

    private static Instant truncateToMicros(Instant value, String name) {
        return Objects.requireNonNull(value, name + " must not be null")
                .truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * Transitions an ACTIVE account to DISABLED, opening the half-open recovery window
     * {@code [disabledAt, purgeAfter)}.
     */
    void disableForDeletion(Instant disabledAt, Instant purgeAfter) {
        if (this.accountStatus != AccountStatus.ACTIVE) {
            throw new IllegalStateException("Only ACTIVE accounts can be disabled; current=" + this.accountStatus);
        }
        Instant disabledTs = truncateToMicros(disabledAt, "disabledAt");
        Instant purgeTs = truncateToMicros(purgeAfter, "purgeAfter");
        if (disabledTs.isBefore(this.updatedAt)) {
            throw new IllegalArgumentException("disabledAt must not precede previous updatedAt");
        }
        if (purgeTs.isBefore(disabledTs)) {
            throw new IllegalArgumentException("purgeAfter must not precede disabledAt");
        }
        this.accountStatus = AccountStatus.DISABLED;
        this.disabledAt = disabledTs;
        this.purgeAfter = purgeTs;
        this.updatedAt = disabledTs;
    }

    /**
     * Recovers a DISABLED account when {@code disabledAt <= recoveredAt < purgeAfter}.
     * Permanently purged or purging accounts can never be reactivated.
     */
    void recover(Instant recoveredAt) {
        if (this.accountStatus != AccountStatus.DISABLED) {
            throw new IllegalStateException("Only DISABLED accounts can be recovered; current=" + this.accountStatus);
        }
        Instant ts = truncateToMicros(recoveredAt, "recoveredAt");
        if (ts.isBefore(this.updatedAt)) {
            throw new IllegalArgumentException("recoveredAt must not precede previous updatedAt");
        }
        if (ts.isBefore(this.disabledAt)) {
            throw new IllegalArgumentException("recoveredAt must not precede disabledAt");
        }
        if (!ts.isBefore(this.purgeAfter)) {
            throw new IllegalStateException("Account recovery window has expired");
        }
        this.accountStatus = AccountStatus.ACTIVE;
        this.role = UserRole.USER;
        this.disabledAt = null;
        this.purgeAfter = null;
        this.updatedAt = ts;
    }

    /**
     * Transitions a DISABLED account to PURGING when {@code startedAt >= purgeAfter}.
     */
    void beginPurge(Instant startedAt) {
        if (this.accountStatus != AccountStatus.DISABLED) {
            throw new IllegalStateException("Only DISABLED accounts can begin purge; current=" + this.accountStatus);
        }
        Instant ts = truncateToMicros(startedAt, "startedAt");
        if (ts.isBefore(this.updatedAt)) {
            throw new IllegalArgumentException("startedAt must not precede previous updatedAt");
        }
        if (ts.isBefore(this.purgeAfter)) {
            throw new IllegalStateException("Cannot begin purge before purgeAfter timestamp");
        }
        this.accountStatus = AccountStatus.PURGING;
        this.updatedAt = ts;
    }

    /**
     * Marks a PURGING account as permanently PURGED.
     */
    void markPurged(Instant completedAt) {
        if (this.accountStatus != AccountStatus.PURGING) {
            throw new IllegalStateException("Only PURGING accounts can be marked PURGED; current=" + this.accountStatus);
        }
        Instant ts = truncateToMicros(completedAt, "completedAt");
        if (ts.isBefore(this.updatedAt)) {
            throw new IllegalArgumentException("completedAt must not precede previous updatedAt");
        }
        this.accountStatus = AccountStatus.PURGED;
        this.updatedAt = ts;
    }

    @PostLoad
    @PostPersist
    private void markNotNew() {
        this.isNew = false;
    }

    @Override
    public UUID getId() {
        return userId;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    UUID getUserId() {
        return userId;
    }

    String getEmail() {
        return email;
    }

    String getPasswordHash() {
        return passwordHash;
    }

    void promoteToAdmin(Instant at) {
        if (this.accountStatus != AccountStatus.ACTIVE) {
            throw new IllegalStateException("Only ACTIVE accounts can be promoted to ADMIN");
        }
        Instant ts = truncateToMicros(at, "updatedAt");
        if (ts.isBefore(this.updatedAt)) {
            ts = this.updatedAt;
        }
        this.role = UserRole.ADMIN;
        this.updatedAt = ts;
    }

    void approve(Instant at) {
        if (this.accountStatus != AccountStatus.ACTIVE) {
            throw new IllegalStateException("Only ACTIVE accounts can be approved");
        }
        if (this.approvalStatus != ApprovalStatus.PENDING_APPROVAL) {
            throw new IllegalStateException("Only PENDING_APPROVAL accounts can be approved; current=" + this.approvalStatus);
        }
        Instant ts = monotonicTimestamp(at);
        this.approvalStatus = ApprovalStatus.APPROVED;
        this.approvalUpdatedAt = ts;
        this.updatedAt = ts;
    }

    void reject(Instant at) {
        if (this.accountStatus != AccountStatus.ACTIVE) {
            throw new IllegalStateException("Only ACTIVE accounts can be rejected");
        }
        if (this.approvalStatus != ApprovalStatus.PENDING_APPROVAL) {
            throw new IllegalStateException("Only PENDING_APPROVAL accounts can be rejected; current=" + this.approvalStatus);
        }
        Instant ts = monotonicTimestamp(at);
        this.approvalStatus = ApprovalStatus.REJECTED;
        this.approvalUpdatedAt = ts;
        this.updatedAt = ts;
    }

    void suspend(Instant at) {
        if (this.accountStatus != AccountStatus.ACTIVE) {
            throw new IllegalStateException("Only ACTIVE accounts can be suspended");
        }
        if (this.approvalStatus == ApprovalStatus.REJECTED) {
            throw new IllegalStateException("REJECTED accounts cannot be suspended");
        }
        Instant ts = monotonicTimestamp(at);
        this.approvalStatus = ApprovalStatus.SUSPENDED;
        this.approvalUpdatedAt = ts;
        this.updatedAt = ts;
    }

    void reactivate(Instant at) {
        if (this.accountStatus != AccountStatus.ACTIVE) {
            throw new IllegalStateException("Only ACTIVE accounts can be reactivated");
        }
        if (this.approvalStatus != ApprovalStatus.SUSPENDED) {
            throw new IllegalStateException("Only SUSPENDED accounts can be reactivated; current=" + this.approvalStatus);
        }
        Instant ts = monotonicTimestamp(at);
        this.approvalStatus = ApprovalStatus.APPROVED;
        this.approvalUpdatedAt = ts;
        this.updatedAt = ts;
    }

    /**
     * Atomically verifies email ownership and establishes the owner's Argon2id password.
     * Refuses to run on already-verified accounts so verified passwords can never be reset
     * through registration or verification endpoints.
     */
    void establishPasswordAndVerifyEmail(String encodedArgon2Hash, Instant at) {
        if (this.emailVerified) {
            throw new IllegalStateException("Verified accounts cannot establish a new password via email verification");
        }
        String validHash = validatePasswordHash(encodedArgon2Hash);
        if (UNSET_PASSWORD_HASH.equals(validHash)) {
            throw new IllegalArgumentException("Password hash must be a usable encoded credential");
        }
        Instant ts = monotonicTimestamp(at);
        this.passwordHash = validHash;
        this.emailVerified = true;
        this.emailVerifiedAt = ts;
        this.updatedAt = ts;
    }

    /**
     * Replaces the password hash for an eligible verified, active, non-restricted account.
     * Never alters role, approval status, or email verification state.
     */
    void resetPassword(String encodedArgon2Hash, Instant at) {
        if (this.accountStatus != AccountStatus.ACTIVE) {
            throw new IllegalStateException("Only ACTIVE accounts can reset password");
        }
        if (!this.emailVerified) {
            throw new IllegalStateException("Only verified accounts can reset password");
        }
        if (this.approvalStatus == ApprovalStatus.REJECTED || this.approvalStatus == ApprovalStatus.SUSPENDED) {
            throw new IllegalStateException("Restricted accounts cannot reset password");
        }
        String validHash = validatePasswordHash(encodedArgon2Hash);
        if (UNSET_PASSWORD_HASH.equals(validHash)) {
            throw new IllegalArgumentException("Password hash must be a usable encoded credential");
        }
        this.passwordHash = validHash;
        this.updatedAt = monotonicTimestamp(at);
    }

    boolean hasUsablePassword() {
        return !UNSET_PASSWORD_HASH.equals(this.passwordHash);
    }

    void markEmailVerified(Instant at) {
        if (this.emailVerified) {
            return;
        }
        Instant ts = monotonicTimestamp(at);
        this.emailVerified = true;
        this.emailVerifiedAt = ts;
        this.updatedAt = ts;
    }

    boolean isEmailVerified() {
        return emailVerified;
    }

    Instant getEmailVerifiedAt() {
        return emailVerifiedAt;
    }

    private Instant monotonicTimestamp(Instant at) {
        Instant ts = truncateToMicros(at, "updatedAt");
        return ts.isBefore(this.updatedAt) ? this.updatedAt : ts;
    }

    AccountStatus getAccountStatus() {
        return accountStatus;
    }

    UserRole getRole() {
        return role;
    }

    ApprovalStatus getApprovalStatus() {
        return approvalStatus;
    }

    Instant getApprovalUpdatedAt() {
        return approvalUpdatedAt;
    }

    Instant getDisabledAt() {
        return disabledAt;
    }

    Instant getPurgeAfter() {
        return purgeAfter;
    }

    Instant getCreatedAt() {
        return createdAt;
    }

    Instant getUpdatedAt() {
        return updatedAt;
    }

    @Override
    public final boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (other == null || Hibernate.getClassLazy(this) != Hibernate.getClassLazy(other)) {
            return false;
        }
        // Read identifiers via LazyInitializer for HibernateProxy so equality does not
        // rely on direct field reads (which are null on uninitialized proxies).
        UUID thisId = extractId(this);
        return thisId != null && thisId.equals(extractId(other));
    }

    @Override
    public final int hashCode() {
        // Stable across transient, managed, detached, and proxy states (app-assigned immutable UUID).
        return Objects.hashCode(extractId(this));
    }

    private static UUID extractId(Object entity) {
        if (entity instanceof HibernateProxy proxy) {
            return (UUID) proxy.getHibernateLazyInitializer().getIdentifier();
        }
        return ((UserEntity) entity).userId;
    }

    @Override
    public String toString() {
        // Never expose passwordHash or email in logs/debugging output.
        return "UserEntity{userId=" + userId + ", accountStatus=" + accountStatus
                + ", approvalStatus=" + approvalStatus + ", emailVerified=" + emailVerified
                + ", role=" + role + "}";
    }
}

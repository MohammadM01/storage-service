package com.objectstorage.identity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * JPA entity mapped to {@code password_reset_tokens} (V16__add_password_reset_tokens.sql).
 * Physically separated from {@code recovery_tokens} (account deletion recovery) and
 * {@code email_verification_tokens} (email verification/claim).
 */
@Entity
@Table(name = "password_reset_tokens")
class PasswordResetTokenEntity implements Persistable<UUID> {

    @Id
    @Column(name = "token_id", nullable = false, updatable = false)
    private UUID tokenId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "token_hash", nullable = false, updatable = false, length = 64)
    private String tokenHash;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "consumed_at")
    private Instant consumedAt;

    @Column(name = "invalidated_at")
    private Instant invalidatedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean isNew = true;

    protected PasswordResetTokenEntity() {
        // Required by JPA.
    }

    static PasswordResetTokenEntity create(UUID userId,
                                           String tokenHash,
                                           Instant createdAt,
                                           Instant expiresAt) {
        PasswordResetTokenEntity entity = new PasswordResetTokenEntity();
        entity.tokenId = UUID.randomUUID();
        entity.userId = Objects.requireNonNull(userId, "userId must not be null");
        if (tokenHash == null || tokenHash.length() != 64) {
            throw new IllegalArgumentException("tokenHash must be a 64-character SHA-256 hex digest");
        }
        entity.tokenHash = tokenHash;
        entity.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null")
                .truncatedTo(ChronoUnit.MICROS);
        entity.expiresAt = Objects.requireNonNull(expiresAt, "expiresAt must not be null")
                .truncatedTo(ChronoUnit.MICROS);
        if (!entity.expiresAt.isAfter(entity.createdAt)) {
            throw new IllegalArgumentException("expiresAt must be after createdAt");
        }
        entity.isNew = true;
        return entity;
    }

    @PostLoad
    @PostPersist
    private void markNotNew() {
        this.isNew = false;
    }

    @Override
    public UUID getId() {
        return tokenId;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    UUID getTokenId() {
        return tokenId;
    }

    @Override
    public String toString() {
        return "PasswordResetTokenEntity{tokenId=" + tokenId + ", userId=" + userId + "}";
    }
}

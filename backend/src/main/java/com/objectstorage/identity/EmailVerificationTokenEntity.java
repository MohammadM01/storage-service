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
 * JPA entity mapped to {@code email_verification_tokens} (V15__add_email_verification.sql).
 * Stores only lowercase SHA-256 hex digests — raw verification tokens are never persisted.
 */
@Entity
@Table(name = "email_verification_tokens")
class EmailVerificationTokenEntity implements Persistable<UUID> {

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

    protected EmailVerificationTokenEntity() {
        // Required by JPA.
    }

    static EmailVerificationTokenEntity create(UUID userId,
                                               String tokenHash,
                                               Instant createdAt,
                                               Instant expiresAt) {
        EmailVerificationTokenEntity entity = new EmailVerificationTokenEntity();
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

    UUID getUserId() {
        return userId;
    }

    Instant getExpiresAt() {
        return expiresAt;
    }

    Instant getCreatedAt() {
        return createdAt;
    }

    @Override
    public String toString() {
        // Never expose tokenHash.
        return "EmailVerificationTokenEntity{tokenId=" + tokenId + ", userId=" + userId + "}";
    }
}

package com.objectstorage.identity;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

/**
 * Minimal persistence interface for {@link UserEntity}.
 *
 * Extends {@link Repository} instead of {@code JpaRepository} / {@code CrudRepository}
 * so destructive bulk delete operations are not exposed unintentionally.
 * Database unique constraint {@code uq_users_email} remains authoritative for uniqueness.
 */
interface UserRepository extends Repository<UserEntity, UUID> {

    UserEntity save(UserEntity user);

    UserEntity saveAndFlush(UserEntity user);

    Optional<UserEntity> findById(UUID userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM UserEntity u WHERE u.userId = :userId")
    Optional<UserEntity> findByIdForUpdate(@Param("userId") UUID userId);

    /**
     * Looks up a user by an already-normalized lowercase email.
     */
    Optional<UserEntity> findByEmail(String email);

    /**
     * UX convenience pre-check only; never rely on this alone for uniqueness under concurrency.
     */
    boolean existsByEmail(String email);

    @Query("SELECT u.accountStatus FROM UserEntity u WHERE u.userId = :userId")
    Optional<AccountStatus> findAccountStatusByUserId(@Param("userId") UUID userId);

    @Query("""
            SELECT u.role FROM UserEntity u
            WHERE u.userId = :userId
              AND u.accountStatus = com.objectstorage.identity.AccountStatus.ACTIVE
              AND u.approvalStatus = com.objectstorage.identity.ApprovalStatus.APPROVED
            """)
    Optional<UserRole> findActiveRoleByUserId(@Param("userId") UUID userId);

    @Query("""
            SELECT new com.objectstorage.identity.SessionUserState(
                u.accountStatus, u.approvalStatus, u.role, u.emailVerified)
            FROM UserEntity u
            WHERE u.userId = :userId
            """)
    Optional<SessionUserState> findSessionStateByUserId(@Param("userId") UUID userId);

    long countByApprovalStatus(ApprovalStatus approvalStatus);

    default Optional<UserEntity> findByEmailNormalized(String rawEmail) {
        return findByEmail(UserEntity.normalizeEmail(rawEmail));
    }
}

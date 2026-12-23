package com.objectstorage.identity;

import org.springframework.data.repository.Repository;

import java.util.UUID;

interface PasswordResetTokenRepository extends Repository<PasswordResetTokenEntity, UUID> {
    PasswordResetTokenEntity save(PasswordResetTokenEntity entity);
}

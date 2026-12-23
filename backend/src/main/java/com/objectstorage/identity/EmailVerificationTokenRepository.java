package com.objectstorage.identity;

import org.springframework.data.repository.Repository;

import java.util.UUID;

interface EmailVerificationTokenRepository extends Repository<EmailVerificationTokenEntity, UUID> {
    EmailVerificationTokenEntity save(EmailVerificationTokenEntity entity);
}

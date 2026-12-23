package com.objectstorage.job;

import org.springframework.data.repository.Repository;

import java.util.UUID;

interface BackgroundJobRepository extends Repository<BackgroundJobEntity, UUID> {

    BackgroundJobEntity save(BackgroundJobEntity job);
}

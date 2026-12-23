package com.objectstorage.activity;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.UUID;

interface ActivityEventRepository extends Repository<ActivityEventEntity, UUID> {

    ActivityEventEntity save(ActivityEventEntity event);

    @Query(value = """
            SELECT e FROM ActivityEventEntity e
            WHERE e.ownerUserId = :ownerUserId
              AND (:eventType IS NULL OR e.eventType = :eventType)
            ORDER BY e.occurredAt DESC, e.eventId ASC
            """,
            countQuery = """
            SELECT COUNT(e) FROM ActivityEventEntity e
            WHERE e.ownerUserId = :ownerUserId
              AND (:eventType IS NULL OR e.eventType = :eventType)
            """)
    Page<ActivityEventEntity> findByOwner(@Param("ownerUserId") UUID ownerUserId,
                                          @Param("eventType") ActivityEventType eventType,
                                          Pageable pageable);
}

package com.objectstorage.file;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileEntitiesTest {

    private static final Instant T0 = Instant.parse("2026-12-20T07:00:00.123456789Z");
    private static final Instant T0_MICROS = T0.truncatedTo(ChronoUnit.MICROS);
    private static final String VALID_SHA256 = "a".repeat(64);
    private static final String OBJECT_KEY = "obj/internal/secret-key-001";

    @Test
    void shouldCreatePendingFileWithNullLockVersionAndValidTransitions() {
        UUID ownerId = UUID.randomUUID();
        FileEntity file = FileEntity.createPending(ownerId, "report.pdf", T0);

        assertNotNull(file.getFileId());
        assertEquals(4, file.getFileId().version());
        assertEquals(ownerId, file.getOwnerUserId());
        assertEquals("report.pdf", file.getDisplayName());
        assertEquals(FileState.PENDING_CREATION, file.getFileState());
        assertNull(file.getLockVersion(), "Nullable @Version lets Spring Data treat assigned UUID as new");
        assertEquals(T0_MICROS, file.getCreatedAt());
        assertEquals(T0_MICROS, file.getUpdatedAt());

        Instant t1 = T0_MICROS.plusSeconds(1);
        file.activate(t1);
        assertEquals(FileState.ACTIVE, file.getFileState());
        assertEquals(t1, file.getUpdatedAt());

        Instant t2 = t1.plusSeconds(1);
        file.rename("report-v2.pdf", t2);
        assertEquals("report-v2.pdf", file.getDisplayName());
        assertEquals(t2, file.getUpdatedAt());

        Instant t3 = t2.plusSeconds(1);
        Instant purgeAfter = t3.plus(7, ChronoUnit.DAYS);
        file.softDelete(t3, purgeAfter);
        assertEquals(FileState.SOFT_DELETED, file.getFileState());
        assertEquals(t3, file.getDeletedAt());
        assertEquals(purgeAfter, file.getPurgeAfter());

        Instant t4 = t3.plusSeconds(10);
        file.restoreFromTrash("report-v2 (1).pdf", t4);
        assertEquals(FileState.ACTIVE, file.getFileState());
        assertEquals("report-v2 (1).pdf", file.getDisplayName());
        assertNull(file.getDeletedAt());
        assertNull(file.getPurgeAfter());

        Instant t5 = t4.plusSeconds(1);
        file.beginPurge(t5);
        assertEquals(FileState.PENDING_PURGE, file.getFileState());

        Instant t6 = t5.plusSeconds(5);
        file.markPurged(t6);
        assertEquals(FileState.PURGED, file.getFileState());
        assertEquals(t6, file.getUpdatedAt());
        assertEquals(T0_MICROS, file.getCreatedAt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", " lead.pdf", "trail.pdf ", "\tbad.pdf"})
    void shouldRejectInvalidFilenames(String badName) {
        assertThrows(IllegalArgumentException.class,
                () -> FileEntity.createPending(UUID.randomUUID(), badName, T0));
    }

    @Test
    void shouldRejectInvalidFileTransitionsBackwardsTimestampsAndPreserveState() {
        UUID ownerId = UUID.randomUUID();
        assertThrows(NullPointerException.class, () -> FileEntity.createPending(null, "a.pdf", T0));
        assertThrows(IllegalArgumentException.class, () -> FileEntity.createPending(ownerId, null, T0));
        assertThrows(IllegalArgumentException.class,
                () -> FileEntity.createPending(ownerId, "a".repeat(256), T0));

        FileEntity file = FileEntity.createPending(ownerId, "keep.pdf", T0);
        assertThrows(IllegalStateException.class, () -> file.rename("new.pdf", T0_MICROS));
        assertThrows(IllegalStateException.class, () -> file.softDelete(T0_MICROS, T0_MICROS.plusSeconds(60)));
        assertThrows(IllegalStateException.class, () -> file.beginPurge(T0_MICROS));
        assertThrows(IllegalArgumentException.class, () -> file.activate(T0_MICROS.minus(1, ChronoUnit.MICROS)));
        assertEquals(FileState.PENDING_CREATION, file.getFileState());
        assertEquals(T0_MICROS, file.getUpdatedAt());

        Instant t1 = T0_MICROS.plusSeconds(10);
        file.activate(t1);
        assertThrows(IllegalArgumentException.class, () -> file.softDelete(t1, t1.minusSeconds(1)));
        assertEquals(FileState.ACTIVE, file.getFileState());
        assertNull(file.getDeletedAt());

        assertThrows(IllegalArgumentException.class, () -> file.rename("bad.pdf", t1.minusSeconds(1)));
        assertEquals("keep.pdf", file.getDisplayName());
        assertEquals(t1, file.getUpdatedAt());

        // FAILED terminal state rejects reactivation
        FileEntity failing = FileEntity.createPending(ownerId, "fail.pdf", T0);
        failing.markFailed(t1);
        assertThrows(IllegalStateException.class, () -> failing.activate(t1.plusSeconds(1)));
    }

    @Test
    void shouldValidateFileVersionCreationLifecycleFencingAndRedactObjectKey() {
        UUID fileId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        FileVersionEntity v = FileVersionEntity.createPending(
                fileId, ownerId, 1, OBJECT_KEY, 1024L, "application/pdf", null, T0);

        assertTrue(v.isNew());
        assertNull(v.getSha256Hex(), "PENDING version may temporarily lack checksum");
        assertEquals(FileVersionState.PENDING, v.getVersionState());
        assertEquals(0L, v.getFencingToken());
        assertFalse(v.toString().contains(OBJECT_KEY), "objectKey must not appear in toString()");

        // Invalid creation inputs
        assertThrows(IllegalArgumentException.class,
                () -> FileVersionEntity.createPending(fileId, ownerId, 0, OBJECT_KEY, 10L, "text/plain", null, T0));
        assertThrows(IllegalArgumentException.class,
                () -> FileVersionEntity.createPending(fileId, ownerId, 1, OBJECT_KEY, 0L, "text/plain", null, T0));
        assertThrows(IllegalArgumentException.class,
                () -> FileVersionEntity.createPending(fileId, ownerId, 1, OBJECT_KEY, -5L, "text/plain", null, T0));
        assertThrows(IllegalArgumentException.class,
                () -> FileVersionEntity.createPending(fileId, ownerId, 1, "  bad", 10L, "text/plain", null, T0));
        assertThrows(IllegalArgumentException.class,
                () -> FileVersionEntity.createPending(fileId, ownerId, 1, OBJECT_KEY, 10L, "text/plain", "BAD", T0));

        // Activation requires valid lowercase 64-char hex SHA-256
        assertThrows(IllegalArgumentException.class, () -> v.activate(null));
        assertThrows(IllegalArgumentException.class, () -> v.activate("A".repeat(64)));
        assertEquals(FileVersionState.PENDING, v.getVersionState());

        v.activate(VALID_SHA256);
        assertEquals(FileVersionState.ACTIVE, v.getVersionState());
        assertEquals(VALID_SHA256, v.getSha256Hex());

        v.markSuperseded();
        assertEquals(FileVersionState.SUPERSEDED, v.getVersionState());
        assertEquals(VALID_SHA256, v.getSha256Hex());

        // Cannot jump back to ACTIVE
        assertThrows(IllegalStateException.class, () -> v.activate(VALID_SHA256));

        // Irreversible cleanup authorization with monotonic fencing token
        assertThrows(IllegalArgumentException.class, () -> v.markPendingCleanup(-1L));
        v.markPendingCleanup(3L);
        assertEquals(FileVersionState.PENDING_CLEANUP, v.getVersionState());
        assertEquals(3L, v.getFencingToken());

        // Stale token or backwards purgedAt rejected without mutating state
        assertThrows(IllegalStateException.class, () -> v.markPurged(T0_MICROS.plusSeconds(1), 2L));
        assertThrows(IllegalArgumentException.class,
                () -> v.markPurged(T0_MICROS.minus(1, ChronoUnit.MICROS), 3L));
        assertEquals(FileVersionState.PENDING_CLEANUP, v.getVersionState());
        assertNull(v.getPurgedAt());

        Instant purgedAt = T0_MICROS.plusSeconds(5);
        v.markPurged(purgedAt, 3L);
        assertEquals(FileVersionState.PURGED, v.getVersionState());
        assertEquals(purgedAt, v.getPurgedAt());
    }

    @Test
    void shouldBaseEqualityOnIds() {
        UUID ownerId = UUID.randomUUID();
        FileEntity f1 = FileEntity.createPending(ownerId, "one.txt", T0);
        FileEntity f2 = FileEntity.createPending(ownerId, "one.txt", T0);
        assertEquals(f1, f1);
        assertNotEquals(f1, f2);

        FileVersionEntity v1 = FileVersionEntity.createPending(
                f1.getFileId(), ownerId, 1, "k1", 10L, "text/plain", null, T0);
        FileVersionEntity v2 = FileVersionEntity.createPending(
                f1.getFileId(), ownerId, 2, "k2", 10L, "text/plain", null, T0);
        assertEquals(v1, v1);
        assertNotEquals(v1, v2);
    }
}

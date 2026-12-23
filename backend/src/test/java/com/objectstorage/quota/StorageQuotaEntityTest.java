package com.objectstorage.quota;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageQuotaEntityTest {

    private static final long MIB = 1024L * 1024L;
    private static final long TWO_GIB = 2_147_483_648L;
    private static final Instant T0 = Instant.parse("2026-12-20T03:00:00.123456789Z");
    private static final Instant T0_MICROS = T0.truncatedTo(ChronoUnit.MICROS);

    @Test
    void shouldInitializeDefault2GiBQuotaWithZeroCountersAndTruncatedTimestamp() {
        UUID userId = UUID.randomUUID();
        StorageQuotaEntity quota = StorageQuotaEntity.initializeDefault(userId, T0);

        assertEquals(userId, quota.getUserId());
        assertEquals(userId, quota.getId());
        assertTrue(quota.isNew());
        assertEquals(TWO_GIB, quota.getMaxQuotaBytes());
        assertEquals(TWO_GIB, StorageQuotaEntity.DEFAULT_MAX_QUOTA_BYTES);
        assertEquals(0L, quota.getActiveBytes());
        assertEquals(0L, quota.getHistoricalBytes());
        assertEquals(0L, quota.getRecycleBinBytes());
        assertEquals(0L, quota.getPendingCleanupBytes());
        assertEquals(0L, quota.getReservedBytes());
        assertEquals(0L, quota.getTotalAccountedBytes());
        assertEquals(TWO_GIB, quota.getAvailableBytes());
        assertEquals(T0_MICROS, quota.getUpdatedAt());
        assertTrue(quota.canReserve(TWO_GIB));
    }

    @Test
    void shouldInitializeCustomPositiveQuotaAndRejectInvalidCreationArguments() {
        UUID userId = UUID.randomUUID();
        StorageQuotaEntity custom = StorageQuotaEntity.initialize(userId, 500L * MIB, T0);
        assertEquals(500L * MIB, custom.getMaxQuotaBytes());
        assertEquals(500L * MIB, custom.getAvailableBytes());

        assertThrows(NullPointerException.class, () -> StorageQuotaEntity.initializeDefault(null, T0));
        assertThrows(NullPointerException.class, () -> StorageQuotaEntity.initializeDefault(userId, null));
        assertThrows(IllegalArgumentException.class, () -> StorageQuotaEntity.initialize(userId, 0L, T0));
        assertThrows(IllegalArgumentException.class, () -> StorageQuotaEntity.initialize(userId, -1L, T0));
        assertThrows(IllegalArgumentException.class, () -> StorageQuotaEntity.initialize(userId, Long.MIN_VALUE, T0));
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L, Long.MIN_VALUE})
    void shouldRejectNonPositiveAmountsAcrossQueriesAndReservationOperations(long badBytes) {
        StorageQuotaEntity quota = StorageQuotaEntity.initialize(UUID.randomUUID(), 500L * MIB, T0);

        assertThrows(IllegalArgumentException.class, () -> quota.canReserve(badBytes));
        assertThrows(IllegalArgumentException.class, () -> quota.reserve(badBytes, T0_MICROS));
        assertThrows(IllegalArgumentException.class, () -> quota.releaseReservation(badBytes, T0_MICROS));
        assertThrows(IllegalArgumentException.class, () -> quota.convertReservationToActive(badBytes, T0_MICROS));
        assertThrows(IllegalArgumentException.class, () -> quota.moveActiveToHistorical(badBytes, T0_MICROS));
        assertThrows(IllegalArgumentException.class, () -> quota.moveHistoricalToPendingCleanup(badBytes, T0_MICROS));
        assertThrows(IllegalArgumentException.class, () -> quota.moveRecycleBinToPendingCleanup(badBytes, T0_MICROS));
        assertThrows(IllegalArgumentException.class, () -> quota.releasePendingCleanup(badBytes, T0_MICROS));
        assertSnapshot(quota, 0L, 0L, 0L, 0L, 0L, T0_MICROS);
    }

    @Test
    void shouldReserveExactCapacityRejectOverflowAndPreserveState() {
        StorageQuotaEntity quota = StorageQuotaEntity.initialize(UUID.randomUUID(), 500L * MIB, T0);
        Instant t1 = T0_MICROS.plusSeconds(1);
        Instant t2 = t1.plusSeconds(1);

        quota.reserve(500L * MIB, t1);
        assertSnapshot(quota, 0L, 0L, 0L, 0L, 500L * MIB, t1);
        assertEquals(0L, quota.getAvailableBytes());
        assertFalse(quota.canReserve(1L));

        assertThrows(IllegalStateException.class, () -> quota.reserve(1L, t2));
        assertSnapshot(quota, 0L, 0L, 0L, 0L, 500L * MIB, t1);

        // Releasing more than reserved is rejected without mutation
        assertThrows(IllegalStateException.class, () -> quota.releaseReservation(500L * MIB + 1L, t2));
        assertSnapshot(quota, 0L, 0L, 0L, 0L, 500L * MIB, t1);

        // Partial release restores exact available bytes
        quota.releaseReservation(200L * MIB, t2);
        assertSnapshot(quota, 0L, 0L, 0L, 0L, 300L * MIB, t2);
        assertEquals(200L * MIB, quota.getAvailableBytes());
    }

    @Test
    void shouldConvertReservationToActiveWithoutDoubleCounting() {
        // Worked example: Active = 500 MiB, Reserved = 200 MiB, Total = 700 MiB
        // After conversion: Active = 700 MiB, Reserved = 0 MiB, Total = 700 MiB
        StorageQuotaEntity quota = StorageQuotaEntity.initialize(UUID.randomUUID(), 1000L * MIB, T0);
        Instant t1 = T0_MICROS.plusSeconds(1);
        Instant t2 = t1.plusSeconds(1);
        Instant t3 = t2.plusSeconds(1);
        Instant t4 = t3.plusSeconds(1);

        quota.reserve(500L * MIB, t1);
        quota.convertReservationToActive(500L * MIB, t2);
        quota.reserve(200L * MIB, t3);
        assertSnapshot(quota, 500L * MIB, 0L, 0L, 0L, 200L * MIB, t3);
        assertEquals(700L * MIB, quota.getTotalAccountedBytes());

        quota.convertReservationToActive(200L * MIB, t4);
        assertSnapshot(quota, 700L * MIB, 0L, 0L, 0L, 0L, t4);
        assertEquals(700L * MIB, quota.getTotalAccountedBytes());
        assertEquals(300L * MIB, quota.getAvailableBytes());

        // Attempting to convert again fails (underflow guard)
        assertThrows(IllegalStateException.class, () -> quota.convertReservationToActive(1L, t4.plusSeconds(1)));
        assertSnapshot(quota, 700L * MIB, 0L, 0L, 0L, 0L, t4);
    }

    @Test
    void shouldAccountVersionReplacementAndHistoricalRetention() {
        StorageQuotaEntity quota = StorageQuotaEntity.initialize(UUID.randomUUID(), 1000L * MIB, T0);
        Instant t1 = T0_MICROS.plusSeconds(1);
        Instant t2 = t1.plusSeconds(1);
        Instant t3 = t2.plusSeconds(1);
        Instant t4 = t3.plusSeconds(1);
        Instant t5 = t4.plusSeconds(1);

        // V1: 120 MiB active
        quota.reserve(120L * MIB, t1);
        quota.convertReservationToActive(120L * MIB, t2);

        // V2: 200 MiB reserved -> atomically replaces 120 MiB V1 (different sizes)
        quota.reserve(200L * MIB, t3);
        quota.replaceActiveVersion(120L * MIB, 200L * MIB, t4);
        assertSnapshot(quota, 200L * MIB, 120L * MIB, 0L, 0L, 0L, t4);
        assertEquals(320L * MIB, quota.getTotalAccountedBytes());

        // Standalone moveActiveToHistorical preserves total accounted bytes
        quota.moveActiveToHistorical(50L * MIB, t5);
        assertSnapshot(quota, 150L * MIB, 170L * MIB, 0L, 0L, 0L, t5);

        // Reject underflow on either source bucket without mutating state
        assertThrows(IllegalStateException.class,
                () -> quota.replaceActiveVersion(151L * MIB, 10L * MIB, t5.plusSeconds(1)));
        assertThrows(IllegalStateException.class,
                () -> quota.replaceActiveVersion(10L * MIB, 1L, t5.plusSeconds(1)));
        assertThrows(IllegalStateException.class,
                () -> quota.moveActiveToHistorical(151L * MIB, t5.plusSeconds(1)));
        assertSnapshot(quota, 150L * MIB, 170L * MIB, 0L, 0L, 0L, t5);
    }

    @Test
    void shouldConserveQuotaAcrossRecycleBinAndPendingCleanupUntilConfirmedRelease() {
        StorageQuotaEntity quota = StorageQuotaEntity.initialize(UUID.randomUUID(), 1000L * MIB, T0);
        Instant t = T0_MICROS;

        quota.reserve(300L * MIB, t = t.plusSeconds(1));
        quota.convertReservationToActive(300L * MIB, t = t.plusSeconds(1));
        quota.reserve(100L * MIB, t = t.plusSeconds(1));
        quota.replaceActiveVersion(300L * MIB, 100L * MIB, t = t.plusSeconds(1));
        // Now: active=100, historical=300, total=400, available=600
        assertSnapshot(quota, 100L * MIB, 300L * MIB, 0L, 0L, 0L, t);

        // Soft delete moves active+historical into recycle bin; available stays 600 MiB
        quota.moveToRecycleBin(100L * MIB, 200L * MIB, t = t.plusSeconds(1));
        assertSnapshot(quota, 0L, 100L * MIB, 300L * MIB, 0L, 0L, t);
        assertEquals(600L * MIB, quota.getAvailableBytes());

        // Restore moves active+historical back; available stays 600 MiB
        quota.restoreFromRecycleBin(100L * MIB, 200L * MIB, t = t.plusSeconds(1));
        assertSnapshot(quota, 100L * MIB, 300L * MIB, 0L, 0L, 0L, t);
        assertEquals(600L * MIB, quota.getAvailableBytes());

        // Prune historical version to pending cleanup; available stays 600 MiB
        quota.moveHistoricalToPendingCleanup(100L * MIB, t = t.plusSeconds(1));
        assertSnapshot(quota, 100L * MIB, 200L * MIB, 0L, 100L * MIB, 0L, t);
        assertEquals(600L * MIB, quota.getAvailableBytes());

        // Soft-delete remaining bytes and purge recycle bin to pending cleanup
        quota.moveToRecycleBin(50L * MIB, 50L * MIB, t = t.plusSeconds(1));
        quota.moveRecycleBinToPendingCleanup(100L * MIB, t = t.plusSeconds(1));
        assertSnapshot(quota, 50L * MIB, 150L * MIB, 0L, 200L * MIB, 0L, t);

        // Manual permanent delete of active file moves remaining bytes directly to pending cleanup
        quota.moveFileToPendingCleanup(50L * MIB, 150L * MIB, t = t.plusSeconds(1));
        assertSnapshot(quota, 0L, 0L, 0L, 400L * MIB, 0L, t);
        assertEquals(600L * MIB, quota.getAvailableBytes());

        // Confirmed physical cleanup releases pending cleanup and raises available storage
        quota.releasePendingCleanup(250L * MIB, t = t.plusSeconds(1));
        assertSnapshot(quota, 0L, 0L, 0L, 150L * MIB, 0L, t);
        assertEquals(850L * MIB, quota.getAvailableBytes());

        // Over-releasing pending cleanup fails without mutation
        Instant overReleaseTs = t.plusSeconds(1);
        assertThrows(IllegalStateException.class, () -> quota.releasePendingCleanup(151L * MIB, overReleaseTs));
        assertSnapshot(quota, 0L, 0L, 0L, 150L * MIB, 0L, t);
    }

    @Test
    void shouldHandleLongMaxValueBoundaryAndPreventArithmeticOverflow() {
        StorageQuotaEntity quota = StorageQuotaEntity.initialize(UUID.randomUUID(), Long.MAX_VALUE, T0);
        Instant t1 = T0_MICROS.plusSeconds(1);
        Instant t2 = t1.plusSeconds(1);

        quota.reserve(100L, t1);
        assertEquals(Long.MAX_VALUE - 100L, quota.getAvailableBytes());
        assertFalse(quota.canReserve(Long.MAX_VALUE));
        assertThrows(IllegalStateException.class, () -> quota.reserve(Long.MAX_VALUE, t2));
        assertSnapshot(quota, 0L, 0L, 0L, 0L, 100L, t1);

        // Exact fill to Long.MAX_VALUE works without overflow
        quota.reserve(Long.MAX_VALUE - 100L, t2);
        assertEquals(Long.MAX_VALUE, quota.getTotalAccountedBytes());
        assertEquals(0L, quota.getAvailableBytes());
        assertThrows(IllegalStateException.class, () -> quota.reserve(1L, t2.plusSeconds(1)));

        // Pair-sum overflow checks on multi-bucket transfers reject before mutating state
        assertThrows(ArithmeticException.class,
                () -> quota.moveToRecycleBin(Long.MAX_VALUE, 1L, t2.plusSeconds(1)));
        assertThrows(ArithmeticException.class,
                () -> quota.restoreFromRecycleBin(Long.MAX_VALUE, 1L, t2.plusSeconds(1)));
        assertThrows(ArithmeticException.class,
                () -> quota.moveFileToPendingCleanup(Long.MAX_VALUE, 1L, t2.plusSeconds(1)));
        assertSnapshot(quota, 0L, 0L, 0L, 0L, Long.MAX_VALUE, t2);
    }

    @Test
    void shouldRejectBackwardsTimestampZeroMultiBucketMovesAndNegativePartsWithoutMutation() {
        StorageQuotaEntity quota = StorageQuotaEntity.initialize(UUID.randomUUID(), 500L * MIB, T0);
        Instant t1 = T0_MICROS.plusSeconds(5);
        quota.reserve(100L * MIB, t1);
        quota.convertReservationToActive(100L * MIB, t1);

        Instant backwards = t1.minus(1, ChronoUnit.MICROS);
        assertThrows(IllegalArgumentException.class, () -> quota.reserve(10L, backwards));
        assertThrows(IllegalArgumentException.class, () -> quota.moveActiveToHistorical(10L, backwards));
        assertThrows(IllegalArgumentException.class, () -> quota.moveToRecycleBin(10L, 0L, backwards));
        assertThrows(IllegalArgumentException.class, () -> quota.moveFileToPendingCleanup(10L, 0L, backwards));
        assertThrows(NullPointerException.class, () -> quota.reserve(10L, null));

        // Both zero or any negative argument rejected
        assertThrows(IllegalArgumentException.class, () -> quota.moveToRecycleBin(0L, 0L, t1));
        assertThrows(IllegalArgumentException.class, () -> quota.moveToRecycleBin(-1L, 10L, t1));
        assertThrows(IllegalArgumentException.class, () -> quota.restoreFromRecycleBin(0L, 0L, t1));
        assertThrows(IllegalArgumentException.class, () -> quota.moveFileToPendingCleanup(0L, 0L, t1));

        // Underflow checks on recycle bin & cleanup buckets
        assertThrows(IllegalStateException.class, () -> quota.moveToRecycleBin(101L * MIB, 0L, t1));
        assertThrows(IllegalStateException.class, () -> quota.moveToRecycleBin(0L, 1L, t1));
        assertThrows(IllegalStateException.class, () -> quota.restoreFromRecycleBin(1L, 0L, t1));
        assertThrows(IllegalStateException.class, () -> quota.moveHistoricalToPendingCleanup(1L, t1));
        assertThrows(IllegalStateException.class, () -> quota.moveRecycleBinToPendingCleanup(1L, t1));

        assertSnapshot(quota, 100L * MIB, 0L, 0L, 0L, 0L, t1);
    }

    @Test
    void shouldBaseEqualityOnUserIdAndRenderReadableToString() {
        UUID userId = UUID.randomUUID();
        StorageQuotaEntity a = StorageQuotaEntity.initializeDefault(userId, T0);
        StorageQuotaEntity b = StorageQuotaEntity.initializeDefault(UUID.randomUUID(), T0);

        assertEquals(a, a);
        assertEquals(a.hashCode(), a.hashCode());
        assertNotEquals(a, b);
        assertTrue(a.toString().contains(userId.toString()));
        assertTrue(a.toString().contains(String.valueOf(TWO_GIB)));
    }

    private static void assertSnapshot(StorageQuotaEntity quota,
                                       long active,
                                       long historical,
                                       long recycleBin,
                                       long pendingCleanup,
                                       long reserved,
                                       Instant updatedAt) {
        assertEquals(active, quota.getActiveBytes());
        assertEquals(historical, quota.getHistoricalBytes());
        assertEquals(recycleBin, quota.getRecycleBinBytes());
        assertEquals(pendingCleanup, quota.getPendingCleanupBytes());
        assertEquals(reserved, quota.getReservedBytes());
        assertEquals(updatedAt, quota.getUpdatedAt());
    }
}

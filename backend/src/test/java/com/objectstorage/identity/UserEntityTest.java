package com.objectstorage.identity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UserEntityTest {

    private static final String DUMMY_HASH = "$argon2id$v=19$m=19456,t=2,p=1$synthetic-unit-hash";
    private static final Instant T0 = Instant.parse("2026-12-20T02:00:00.123456789Z");
    private static final Instant T0_MICROS = T0.truncatedTo(ChronoUnit.MICROS);

    @Test
    void shouldCreateActiveUserWithGeneratedUuidNormalizedEmailAndTruncatedTimestamps() {
        UserEntity user = UserEntity.createActive("  Alice.Example@DOMAIN.COM  ", DUMMY_HASH, T0);

        assertNotNull(user.getUserId());
        assertEquals(4, user.getUserId().version());
        assertEquals(user.getUserId(), user.getId());
        assertTrue(user.isNew());
        assertEquals("alice.example@domain.com", user.getEmail());
        assertEquals(DUMMY_HASH, user.getPasswordHash());
        assertEquals(AccountStatus.ACTIVE, user.getAccountStatus());
        assertNull(user.getDisabledAt());
        assertNull(user.getPurgeAfter());
        assertEquals(T0_MICROS, user.getCreatedAt());
        assertEquals(T0_MICROS, user.getUpdatedAt());

        // toString must never leak password hash or raw email
        String rendered = user.toString();
        assertFalse(rendered.contains(DUMMY_HASH));
        assertFalse(rendered.contains("alice.example@domain.com"));
        assertTrue(rendered.contains(user.getUserId().toString()));
    }

    @Test
    void shouldAcceptEmailLengthBoundariesAndNormalizeWithLocaleRoot() {
        UserEntity shortest = UserEntity.createActive("A@B", DUMMY_HASH, T0);
        assertEquals("a@b", shortest.getEmail());

        String longest = "a".repeat(UserEntity.MAX_EMAIL_LENGTH - 12) + "@example.com";
        assertEquals(UserEntity.MAX_EMAIL_LENGTH, longest.length());
        assertEquals(longest, UserEntity.createActive(longest.toUpperCase(java.util.Locale.ROOT), DUMMY_HASH, T0).getEmail());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "ab"})
    void shouldRejectInvalidShortOrBlankEmails(String badEmail) {
        assertThrows(IllegalArgumentException.class, () -> UserEntity.createActive(badEmail, DUMMY_HASH, T0));
    }

    @Test
    void shouldRejectNullOverlongOrBlankMandatoryFields() {
        String tooLongEmail = "a".repeat(UserEntity.MAX_EMAIL_LENGTH + 1);
        String tooLongHash = "h".repeat(UserEntity.MAX_PASSWORD_HASH_LENGTH + 1);

        assertThrows(IllegalArgumentException.class, () -> UserEntity.createActive(null, DUMMY_HASH, T0));
        assertThrows(IllegalArgumentException.class, () -> UserEntity.createActive(tooLongEmail, DUMMY_HASH, T0));
        assertThrows(IllegalArgumentException.class, () -> UserEntity.createActive("a@b.com", null, T0));
        assertThrows(IllegalArgumentException.class, () -> UserEntity.createActive("a@b.com", "   ", T0));
        assertThrows(IllegalArgumentException.class, () -> UserEntity.createActive("a@b.com", tooLongHash, T0));
        assertThrows(NullPointerException.class, () -> UserEntity.createActive("a@b.com", DUMMY_HASH, null));
    }

    @Test
    void shouldRecoverBeforeDeadlineAndRejectAtOrAfterDeadline() {
        Instant disabledAt = T0_MICROS.plus(1, ChronoUnit.HOURS);
        Instant purgeAfter = disabledAt.plus(7, ChronoUnit.DAYS);

        // Immediately before deadline (1 microsecond prior) -> recovery succeeds
        UserEntity recoverable = UserEntity.createActive("recover@example.com", DUMMY_HASH, T0);
        recoverable.disableForDeletion(disabledAt, purgeAfter);
        Instant oneMicroBefore = purgeAfter.minus(1, ChronoUnit.MICROS);
        recoverable.recover(oneMicroBefore);
        assertEquals(AccountStatus.ACTIVE, recoverable.getAccountStatus());
        assertNull(recoverable.getDisabledAt());
        assertNull(recoverable.getPurgeAfter());
        assertEquals(oneMicroBefore, recoverable.getUpdatedAt());

        // Exactly at deadline -> recovery rejected; state preserved
        UserEntity atDeadline = UserEntity.createActive("at-deadline@example.com", DUMMY_HASH, T0);
        atDeadline.disableForDeletion(disabledAt, purgeAfter);
        assertThrows(IllegalStateException.class, () -> atDeadline.recover(purgeAfter));
        assertEquals(AccountStatus.DISABLED, atDeadline.getAccountStatus());
        assertEquals(disabledAt, atDeadline.getDisabledAt());
        assertEquals(purgeAfter, atDeadline.getPurgeAfter());
        assertEquals(disabledAt, atDeadline.getUpdatedAt());

        // After deadline -> recovery rejected; state preserved
        assertThrows(IllegalStateException.class, () -> atDeadline.recover(purgeAfter.plus(1, ChronoUnit.MICROS)));
        assertEquals(AccountStatus.DISABLED, atDeadline.getAccountStatus());
        assertEquals(disabledAt, atDeadline.getUpdatedAt());
    }

    @Test
    void shouldAllowPurgeAtOrAfterDeadlineAndRejectBackwardsTimestamps() {
        Instant disabledAt = T0_MICROS.plus(10, ChronoUnit.MINUTES);
        Instant purgeAfter = disabledAt.plus(7, ChronoUnit.DAYS);

        // 1 microsecond before purgeAfter -> purge rejected; state preserved
        UserEntity user = UserEntity.createActive("window@example.com", DUMMY_HASH, T0);
        user.disableForDeletion(disabledAt, purgeAfter);
        assertThrows(IllegalStateException.class, () -> user.beginPurge(purgeAfter.minus(1, ChronoUnit.MICROS)));
        assertEquals(AccountStatus.DISABLED, user.getAccountStatus());
        assertEquals(disabledAt, user.getUpdatedAt());

        // Exactly at purgeAfter -> purge allowed
        user.beginPurge(purgeAfter);
        assertEquals(AccountStatus.PURGING, user.getAccountStatus());
        assertEquals(purgeAfter, user.getUpdatedAt());

        // markPurged before beginPurge timestamp -> rejected; state preserved
        assertThrows(IllegalArgumentException.class, () -> user.markPurged(purgeAfter.minus(1, ChronoUnit.MICROS)));
        assertEquals(AccountStatus.PURGING, user.getAccountStatus());
        assertEquals(purgeAfter, user.getUpdatedAt());

        // PURGING cannot be reactivated
        assertThrows(IllegalStateException.class, () -> user.recover(purgeAfter));

        // Purge after deadline also succeeds on a separate user
        UserEntity later = UserEntity.createActive("later@example.com", DUMMY_HASH, T0);
        later.disableForDeletion(disabledAt, purgeAfter);
        Instant afterDeadline = purgeAfter.plus(1, ChronoUnit.MICROS);
        later.beginPurge(afterDeadline);
        assertEquals(AccountStatus.PURGING, later.getAccountStatus());
        assertEquals(afterDeadline, later.getUpdatedAt());

        Instant purgedAt = afterDeadline.plus(5, ChronoUnit.MINUTES);
        later.markPurged(purgedAt);
        assertEquals(AccountStatus.PURGED, later.getAccountStatus());
        assertEquals(purgedAt, later.getUpdatedAt());

        // Permanently PURGED account can never be reactivated or purged again
        assertThrows(IllegalStateException.class, () -> later.recover(purgedAt));
        assertThrows(IllegalStateException.class, () -> later.disableForDeletion(purgedAt, purgedAt.plusSeconds(60)));
        assertThrows(IllegalStateException.class, () -> later.beginPurge(purgedAt));
    }

    @Test
    void shouldRejectInvalidLifecycleTransitionsAndPreserveFieldsOnBackwardsTimestamp() {
        UserEntity user = UserEntity.createActive("invalid@example.com", DUMMY_HASH, T0);

        assertThrows(IllegalStateException.class, () -> user.recover(T0_MICROS));
        assertThrows(IllegalStateException.class, () -> user.beginPurge(T0_MICROS));
        assertThrows(IllegalStateException.class, () -> user.markPurged(T0_MICROS));
        assertThrows(IllegalArgumentException.class,
                () -> user.disableForDeletion(T0_MICROS.minusSeconds(1), T0_MICROS.plusSeconds(10)));
        assertEquals(AccountStatus.ACTIVE, user.getAccountStatus());
        assertEquals(T0_MICROS, user.getUpdatedAt());

        assertThrows(IllegalArgumentException.class,
                () -> user.disableForDeletion(T0_MICROS.plusSeconds(10), T0_MICROS.plusSeconds(5)));
        assertEquals(AccountStatus.ACTIVE, user.getAccountStatus());
        assertNull(user.getDisabledAt());

        Instant disabledAt = T0_MICROS.plusSeconds(10);
        Instant purgeAfter = T0_MICROS.plusSeconds(20);
        user.disableForDeletion(disabledAt, purgeAfter);

        // recover before disabledAt/updatedAt fails without mutation
        assertThrows(IllegalArgumentException.class, () -> user.recover(disabledAt.minus(1, ChronoUnit.MICROS)));
        assertEquals(AccountStatus.DISABLED, user.getAccountStatus());
        assertEquals(disabledAt, user.getUpdatedAt());

        // Re-disabling after recovery cannot move updatedAt backwards
        Instant recoveredAt = T0_MICROS.plusSeconds(15);
        user.recover(recoveredAt);
        assertThrows(IllegalArgumentException.class,
                () -> user.disableForDeletion(recoveredAt.minus(1, ChronoUnit.MICROS), purgeAfter));
        assertEquals(AccountStatus.ACTIVE, user.getAccountStatus());
        assertEquals(recoveredAt, user.getUpdatedAt());

        user.disableForDeletion(recoveredAt.plusSeconds(10), recoveredAt.plusSeconds(20));
        assertThrows(IllegalStateException.class,
                () -> user.disableForDeletion(recoveredAt.plusSeconds(12), recoveredAt.plusSeconds(22)));
        assertThrows(IllegalStateException.class, () -> user.markPurged(recoveredAt.plusSeconds(25)));
    }

    @Test
    void shouldBaseEqualitySolelyOnStableUserId() {
        UserEntity a = UserEntity.createActive("a@example.com", DUMMY_HASH, T0);
        UserEntity b = UserEntity.createActive("a@example.com", DUMMY_HASH, T0);

        assertEquals(a, a);
        assertEquals(a.hashCode(), a.hashCode());
        assertNotEquals(a, b);
    }
}

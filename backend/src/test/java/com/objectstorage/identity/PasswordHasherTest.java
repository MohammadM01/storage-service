package com.objectstorage.identity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests exercising the real production Argon2id DelegatingPasswordEncoder configuration.
 * Never reduces production encoding parameters and never logs raw or encoded passwords.
 */
class PasswordHasherTest {

    private static final String EXPECTED_PREFIX = "{argon2}$argon2id$v=19$m=19456,t=2,p=1$";

    private final SecurityConfig securityConfig = new SecurityConfig();
    private final PasswordHasher passwordHasher = new PasswordHasher(securityConfig.passwordEncoder());

    @Test
    void shouldEncodeWithApprovedArgon2idParametersAndRandomSalts() {
        String raw = "Correct-Horse-Battery-Staple-42!";

        EncodedPassword first = passwordHasher.encode(raw);
        EncodedPassword second = passwordHasher.encode(raw);

        assertNotEquals(raw, first.value());
        assertNotEquals(first.value(), second.value(), "Random 16-byte salts must yield distinct hashes");
        assertTrue(first.value().startsWith(EXPECTED_PREFIX),
                "Expected delegated Argon2id prefix with 19 MiB (19456 KiB), t=2, p=1");
        assertTrue(second.value().startsWith(EXPECTED_PREFIX));
        assertTrue(passwordHasher.matches(raw, first));
        assertTrue(passwordHasher.matches(raw, second));
        assertFalse(passwordHasher.matches("Wrong-Password-42!", first));
        assertFalse(passwordHasher.upgradeEncoding(first));

        // EncodedPassword.toString() must stay completely redacted
        assertEquals("EncodedPassword[REDACTED]", first.toString());
        assertFalse(first.toString().contains(first.value()));
        assertFalse(first.toString().contains(raw));
    }

    @Test
    void shouldPreserveUnicodeAndLeadingTrailingWhitespaceVerbatim() {
        String whitespacePassword = "  leading-and-trailing  ";
        EncodedPassword wsHash = passwordHasher.encode(whitespacePassword);
        assertTrue(passwordHasher.matches(whitespacePassword, wsHash));
        assertFalse(passwordHasher.matches(whitespacePassword.trim(), wsHash));

        String unicodePassword = "pässwörd-日本語-ключ-🔐";
        EncodedPassword unicodeHash = passwordHasher.encode(unicodePassword);
        assertTrue(passwordHasher.matches(unicodePassword, unicodeHash));
        assertFalse(passwordHasher.matches("password-wrong", unicodeHash));
    }

    @Test
    void shouldDetectWeakerArgon2ParametersForFutureUpgrade() {
        // Spring Security v5.8 default uses 16 MiB (16384 KiB), weaker than our 19 MiB (19456 KiB) baseline.
        String weakerEncoded = "{argon2}" + org.springframework.security.crypto.argon2.Argon2PasswordEncoder
                .defaultsForSpringSecurity_v5_8()
                .encode("synthetic-upgrade-pw");
        EncodedPassword weaker = new EncodedPassword(weakerEncoded);

        assertTrue(passwordHasher.matches("synthetic-upgrade-pw", weaker));
        assertTrue(passwordHasher.upgradeEncoding(weaker));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "plaintext-password",
            "{noop}plaintext-password",
            "{bcrypt}$2a$10$syntheticinvalidhashvalue",
            "{unknown}$argon2id$v=19$m=19456,t=2,p=1$abc$def",
            "{argon2}$argon2id$v=19$corrupt",
            "$argon2id$v=19$m=19456,t=2,p=1$abc$def"
    })
    void shouldRejectArbitraryOrMalformedStoredHashesSafely(String badStoredHash) {
        assertThrows(IllegalArgumentException.class, () -> new EncodedPassword(badStoredHash));
        assertFalse(passwordHasher.matchesRawHash("plaintext-password", badStoredHash));
    }

    @Test
    void shouldRejectNullOrEmptyInputsSafely() {
        EncodedPassword valid = passwordHasher.encode("synthetic-valid-pw");

        assertThrows(IllegalArgumentException.class, () -> passwordHasher.encode(null));
        assertThrows(IllegalArgumentException.class, () -> passwordHasher.encode(""));
        assertFalse(passwordHasher.matches(null, valid));
        assertFalse(passwordHasher.matches("", valid));
        assertFalse(passwordHasher.matches("synthetic-valid-pw", null));
        assertFalse(passwordHasher.matchesRawHash("synthetic-valid-pw", null));
        assertFalse(passwordHasher.matchesRawHash("synthetic-valid-pw", ""));
        assertThrows(NullPointerException.class, () -> new EncodedPassword(null));
        assertThrows(NullPointerException.class, () -> passwordHasher.upgradeEncoding(null));
    }

    @Test
    void shouldRecordBoundedLocalArgon2idTimingObservation() {
        String samplePassword = "synthetic-timing-sample-password";
        // Short warm-up
        EncodedPassword warm = passwordHasher.encode(samplePassword);
        assertTrue(passwordHasher.matches(samplePassword, warm));
        warm = passwordHasher.encode(samplePassword);
        assertTrue(passwordHasher.matches(samplePassword, warm));

        int samples = 5;
        long[] encodeMs = new long[samples];
        long[] matchMs = new long[samples];
        for (int i = 0; i < samples; i++) {
            long t0 = System.nanoTime();
            EncodedPassword hash = passwordHasher.encode(samplePassword);
            encodeMs[i] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            long t1 = System.nanoTime();
            boolean ok = passwordHasher.matches(samplePassword, hash);
            matchMs[i] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);
            assertTrue(ok);
        }

        Arrays.sort(encodeMs);
        Arrays.sort(matchMs);
        System.out.println("[ARGON2ID TIMING OBSERVATION] samples=" + samples
                + " encodeMs(min=" + encodeMs[0] + ", median=" + encodeMs[samples / 2]
                + ", max=" + encodeMs[samples - 1] + ")"
                + " matchMs(min=" + matchMs[0] + ", median=" + matchMs[samples / 2]
                + ", max=" + matchMs[samples - 1] + ")");
    }
}

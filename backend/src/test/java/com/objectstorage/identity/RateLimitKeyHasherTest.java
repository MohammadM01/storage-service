package com.objectstorage.identity;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateLimitKeyHasherTest {

    private static String randomB64Key() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    @Test
    void hashesKeysDeterministicallyWithHmacSha256AndNeverLeaksPii() {
        String secret = randomB64Key();
        RateLimitKeyHasher hasher = new RateLimitKeyHasher(secret);
        String raw = "login:fail:email:alice@example.test";

        String h1 = hasher.hashKey(raw);
        String h2 = hasher.hashKey(raw);
        String hOther = hasher.hashKey("login:fail:email:bob@example.test");

        assertEquals(64, h1.length());
        assertTrue(h1.matches("^[0-9a-f]{64}$"));
        assertEquals(h1, h2);
        assertNotEquals(h1, hOther);
        assertFalse(h1.contains("alice"));
        assertFalse(h1.contains("example"));

        // Different secret produces completely different digest.
        RateLimitKeyHasher rotated = new RateLimitKeyHasher(randomB64Key());
        assertNotEquals(h1, rotated.hashKey(raw));
    }

    @Test
    void failsClosedWhenSecretMissingOrTooShort() {
        assertThrows(IllegalStateException.class, () -> new RateLimitKeyHasher(""));
        assertThrows(IllegalStateException.class, () -> new RateLimitKeyHasher("   "));
        assertThrows(IllegalStateException.class, () -> new RateLimitKeyHasher("too-short-secret"));
    }

    @Test
    void boundsPolicyScopeCardinalityAgainstRandomInputs() {
        assertEquals("login:fail:ip", RateLimitKeyHasher.boundedScope("login:fail:ip:203.0.113.5"));
        assertEquals("register:ip", RateLimitKeyHasher.boundedScope("register:ip:127.0.0.1"));
        assertEquals("signin:notice", RateLimitKeyHasher.boundedScope("signin:notice:" + UUID.randomUUID() + ":Chrome:Windows:127.0.0.0/24"));
        assertEquals("admin:mutation:user", RateLimitKeyHasher.boundedScope("admin:mutation:user:" + UUID.randomUUID()));
        assertEquals("custom", RateLimitKeyHasher.boundedScope("attacker-random-" + UUID.randomUUID() + ":x"));
    }
}

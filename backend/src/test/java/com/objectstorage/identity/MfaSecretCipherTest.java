package com.objectstorage.identity;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MfaSecretCipherTest {

    private static String randomKeyB64(int byteLength) {
        byte[] bytes = new byte[byteLength];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static MfaProperties props(boolean enabled, String keyId, String keyB64, String previousKeys) {
        MfaProperties p = new MfaProperties();
        p.setEnabled(enabled);
        p.setEncryptionKeyId(keyId);
        p.setEncryptionKey(keyB64);
        p.setPreviousKeys(previousKeys);
        return p;
    }

    @Test
    void encryptDecryptRoundTripUsesUniqueRandomNonces() {
        String key = randomKeyB64(32);
        MfaSecretCipher cipher = new MfaSecretCipher(props(true, "k1", key, ""));
        UUID userId = UUID.randomUUID();
        byte[] secret = "0123456789abcdefghij".getBytes(StandardCharsets.US_ASCII);

        MfaSecretCipher.EncryptedPayload first = cipher.encrypt(userId, secret);
        MfaSecretCipher.EncryptedPayload second = cipher.encrypt(userId, secret);

        assertTrue(cipher.isConfigured());
        assertEquals("k1", first.keyId());
        assertEquals(12, first.nonce().length);
        assertFalse(Arrays.equals(first.nonce(), second.nonce()), "Each encryption must use a fresh CSPRNG nonce");
        assertFalse(Arrays.equals(first.ciphertext(), second.ciphertext()));
        assertArrayEquals(secret, cipher.decrypt(userId, first.ciphertext(), first.nonce(), first.keyId()));
        assertArrayEquals(secret, cipher.decrypt(userId, second.ciphertext(), second.nonce(), second.keyId()));
    }

    @Test
    void rejectsCrossUserAadSwapAndCiphertextTampering() {
        MfaSecretCipher cipher = new MfaSecretCipher(props(true, "k1", randomKeyB64(32), ""));
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        byte[] secret = new byte[20];
        new SecureRandom().nextBytes(secret);

        MfaSecretCipher.EncryptedPayload enc = cipher.encrypt(alice, secret);

        // Swapping ciphertext onto another userId must fail GCM AAD authentication.
        assertThrows(IllegalStateException.class,
                () -> cipher.decrypt(bob, enc.ciphertext(), enc.nonce(), enc.keyId()));

        // Flipping a single ciphertext bit must fail GCM tag verification.
        byte[] tampered = enc.ciphertext().clone();
        tampered[0] ^= 0x01;
        assertThrows(IllegalStateException.class,
                () -> cipher.decrypt(alice, tampered, enc.nonce(), enc.keyId()));
    }

    @Test
    void supportsKeyRotationViaPreviousKeysAndRejectsUnknownKeyId() {
        String k1 = randomKeyB64(32);
        String k2 = randomKeyB64(32);
        UUID userId = UUID.randomUUID();
        byte[] secret = new byte[20];
        new SecureRandom().nextBytes(secret);

        MfaSecretCipher oldCipher = new MfaSecretCipher(props(true, "k1", k1, ""));
        MfaSecretCipher.EncryptedPayload oldEnc = oldCipher.encrypt(userId, secret);

        MfaSecretCipher rotatedCipher = new MfaSecretCipher(props(true, "k2", k2, "k1:" + k1));
        assertEquals("k2", rotatedCipher.activeKeyId());
        assertArrayEquals(secret, rotatedCipher.decrypt(userId, oldEnc.ciphertext(), oldEnc.nonce(), "k1"));

        MfaSecretCipher.EncryptedPayload newEnc = rotatedCipher.encrypt(userId, secret);
        assertEquals("k2", newEnc.keyId());
        assertArrayEquals(secret, rotatedCipher.decrypt(userId, newEnc.ciphertext(), newEnc.nonce(), "k2"));

        assertThrows(IllegalStateException.class,
                () -> rotatedCipher.decrypt(userId, oldEnc.ciphertext(), oldEnc.nonce(), "k-missing"));
    }

    @Test
    void failsClosedWhenEnabledWithoutValidAes256Key() {
        assertThrows(IllegalStateException.class,
                () -> new MfaSecretCipher(props(true, "k1", "", "")));
        assertThrows(IllegalStateException.class,
                () -> new MfaSecretCipher(props(true, "k1", "not-valid-base64!!!", "")));
        assertThrows(IllegalStateException.class,
                () -> new MfaSecretCipher(props(true, "k1", randomKeyB64(16), "")));
        assertThrows(IllegalStateException.class,
                () -> new MfaSecretCipher(props(true, "", randomKeyB64(32), "")));
    }

    @Test
    void disabledWithoutKeyStaysUnconfiguredAndCannotEncrypt() {
        MfaSecretCipher cipher = new MfaSecretCipher(props(false, "", "", ""));
        assertFalse(cipher.isConfigured());
        assertThrows(IllegalStateException.class,
                () -> cipher.encrypt(UUID.randomUUID(), new byte[20]));
    }
}

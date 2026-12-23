package com.objectstorage.identity;

import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Authenticated encryption for TOTP secrets using standard JDK AES-256-GCM:
 * - Unique 96-bit CSPRNG nonce per encryption
 * - 128-bit GCM authentication tag
 * - User-bound AAD ({@code obstrix:mfa:totp:v1:<userId>}) preventing cross-user ciphertext swaps
 * - Key identifier per row supporting seamless future key rotation via {@code MFA_PREVIOUS_KEYS}
 * - Fails safely when MFA is enabled without a valid 32-byte key (never falls back to plaintext)
 */
@Component
class MfaSecretCipher {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int KEY_BYTES = 32; // 256 bits
    private static final int NONCE_BYTES = 12; // 96 bits
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final boolean configured;
    private final String activeKeyId;
    private final Map<String, SecretKey> keyRing;

    MfaSecretCipher(MfaProperties properties) {
        Objects.requireNonNull(properties, "properties must not be null");
        String keyId = properties.getEncryptionKeyId();
        String keyB64 = properties.getEncryptionKey();

        if (!properties.isEnabled() && (keyB64 == null || keyB64.isBlank())) {
            this.configured = false;
            this.activeKeyId = "";
            this.keyRing = Map.of();
            return;
        }

        if (keyB64 == null || keyB64.isBlank()) {
            throw new IllegalStateException(
                    "MFA_ENCRYPTION_KEY is required when app.mfa.enabled=true. Generate a Base64 32-byte random key.");
        }
        if (keyId == null || keyId.isBlank() || keyId.length() > 64) {
            throw new IllegalStateException("MFA_ENCRYPTION_KEY_ID must be non-blank and at most 64 characters.");
        }

        Map<String, SecretKey> ring = new HashMap<>();
        ring.put(keyId, decodeAes256Key(keyB64, "MFA_ENCRYPTION_KEY"));

        String prev = properties.getPreviousKeys();
        if (prev != null && !prev.isBlank()) {
            for (String entry : prev.split(",")) {
                String trimmed = entry.trim();
                if (trimmed.isEmpty()) continue;
                int colon = trimmed.indexOf(':');
                if (colon <= 0 || colon == trimmed.length() - 1) {
                    throw new IllegalStateException("MFA_PREVIOUS_KEYS entries must follow keyId:base64Key format.");
                }
                String oldId = trimmed.substring(0, colon).trim();
                String oldB64 = trimmed.substring(colon + 1).trim();
                ring.putIfAbsent(oldId, decodeAes256Key(oldB64, "MFA_PREVIOUS_KEYS[" + oldId + "]"));
            }
        }

        this.configured = true;
        this.activeKeyId = keyId;
        this.keyRing = Collections.unmodifiableMap(ring);
    }

    record EncryptedPayload(byte[] ciphertext, byte[] nonce, String keyId) {
    }

    boolean isConfigured() {
        return configured;
    }

    String activeKeyId() {
        return activeKeyId;
    }

    EncryptedPayload encrypt(UUID userId, byte[] plaintextSecret) {
        ensureConfigured();
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(plaintextSecret, "plaintextSecret must not be null");

        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        SecretKey key = keyRing.get(activeKeyId);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aadFor(userId));
            byte[] ciphertext = cipher.doFinal(plaintextSecret);
            return new EncryptedPayload(ciphertext, nonce, activeKeyId);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to encrypt MFA secret.", ex);
        }
    }

    byte[] decrypt(UUID userId, byte[] ciphertext, byte[] nonce, String keyId) {
        ensureConfigured();
        Objects.requireNonNull(userId, "userId must not be null");
        SecretKey key = keyRing.get(keyId);
        if (key == null) {
            throw new IllegalStateException("Unknown MFA encryption key ID configured for account.");
        }
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aadFor(userId));
            return cipher.doFinal(ciphertext);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to decrypt or authenticate MFA secret.", ex);
        }
    }

    private void ensureConfigured() {
        if (!configured) {
            throw new IllegalStateException("MFA encryption is not configured.");
        }
    }

    private static byte[] aadFor(UUID userId) {
        return ("obstrix:mfa:totp:v1:" + userId).getBytes(StandardCharsets.UTF_8);
    }

    private static SecretKey decodeAes256Key(String base64, String label) {
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(label + " must be valid Base64 (key value omitted).");
        }
        if (raw.length != KEY_BYTES) {
            throw new IllegalStateException(label + " must decode to exactly 32 bytes (AES-256).");
        }
        return new SecretKeySpec(raw, "AES");
    }
}

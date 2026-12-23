package com.objectstorage.identity;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;

/**
 * Privacy-preserving HMAC-SHA256 key derivation for distributed rate limiting.
 * Ensures plaintext emails, raw IPs, session IDs, and credentials are never stored
 * in {@code rate_limit_windows} or {@code rate_limit_buckets}.
 *
 * Also maps raw key prefixes strictly to a bounded allow-list of low-cardinality
 * {@code policy_scope} values so random client input can never blow up metric cardinality.
 */
final class RateLimitKeyHasher {

    private static final String HMAC_ALG = "HmacSHA256";
    private static final int MIN_SECRET_BYTES = 32;
    private static final HexFormat HEX = HexFormat.of();

    private static final Set<String> KNOWN_SCOPES = Set.of(
            "login:fail:ip",
            "login:fail:email",
            "register:ip",
            "email-verify:confirm:ip",
            "email-verify:resend:ip",
            "pwd-reset:request:ip",
            "pwd-reset:confirm:ip",
            "mfa:challenge:user",
            "mfa:enroll",
            "mfa:enroll-confirm",
            "mfa:regen",
            "mfa:disable",
            "mfa:verify:ip",
            "sessions:revoke",
            "sessions:revoke-others",
            "sessions:revoke-all",
            "signin:notice",
            "signin:notice:hour",
            "share:public:ip",
            "share:create:user",
            "upload:simple:user",
            "upload:mp-init:user",
            "mp:presign:user",
            "mp:verify:user",
            "admin:mutation:user"
    );

    private final SecretKeySpec keySpec;

    RateLimitKeyHasher(String configuredSecret) {
        if (configuredSecret == null || configuredSecret.isBlank()) {
            throw new IllegalStateException(
                    "RATE_LIMIT_HMAC_SECRET is required when app.rate-limit.store=postgres (min 32 bytes / Base64 32 bytes).");
        }
        byte[] raw = decodeSecret(configuredSecret.trim());
        if (raw.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "RATE_LIMIT_HMAC_SECRET must provide at least 32 bytes of entropy (secret omitted).");
        }
        this.keySpec = new SecretKeySpec(raw, HMAC_ALG);
    }

    String hashKey(String rawKey) {
        Objects.requireNonNull(rawKey, "rawKey must not be null");
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(keySpec);
            return HEX.formatHex(mac.doFinal(rawKey.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable for rate limit hashing.", ex);
        }
    }

    static String boundedScope(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return "unknown";
        }
        int lastColon = rawKey.lastIndexOf(':');
        if (lastColon > 0) {
            String prefix = rawKey.substring(0, lastColon);
            if (KNOWN_SCOPES.contains(prefix)) {
                return prefix;
            }
            // Handle signin:notice:<userId>:<browser>:<os>:<ip>
            if (prefix.startsWith("signin:notice:")) {
                return "signin:notice";
            }
            int secondColon = prefix.lastIndexOf(':');
            if (secondColon > 0 && KNOWN_SCOPES.contains(prefix.substring(0, secondColon))) {
                return prefix.substring(0, secondColon);
            }
        }
        return "custom";
    }

    private static byte[] decodeSecret(String value) {
        try {
            byte[] decoded = Base64.getDecoder().decode(value);
            if (decoded.length >= MIN_SECRET_BYTES) {
                return decoded;
            }
        } catch (IllegalArgumentException ignored) {
            // Fall through to UTF-8 raw bytes check for non-Base64 high-entropy secrets.
        }
        return value.getBytes(StandardCharsets.UTF_8);
    }
}

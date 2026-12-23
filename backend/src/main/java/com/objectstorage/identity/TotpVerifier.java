package com.objectstorage.identity;

import com.eatthepath.otp.TimeBasedOneTimePasswordGenerator;
import org.springframework.stereotype.Component;

import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.OptionalLong;
import java.util.regex.Pattern;

/**
 * RFC 6238 TOTP generator and verifier backed by {@code com.eatthepath:java-otp}.
 * - HmacSHA1, 6 digits, 30-second time step (Google & Microsoft Authenticator compatible)
 * - Strictly +/- 1 time step clock skew tolerance
 * - Constant-time code comparison
 * - Returns the matched time step for atomic replay prevention in PostgreSQL
 */
@Component
class TotpVerifier {

    static final int SECRET_BYTES = 20; // 160-bit RFC 6238 recommended minimum
    static final int DIGITS = 6;
    static final Duration PERIOD = Duration.ofSeconds(30);
    static final int MAX_SKEW_STEPS = 1;
    private static final String ALGORITHM = "HmacSHA1";
    private static final Pattern SIX_DIGITS = Pattern.compile("^[0-9]{6}$");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final TimeBasedOneTimePasswordGenerator generator;

    TotpVerifier() {
        try {
            this.generator = new TimeBasedOneTimePasswordGenerator(PERIOD, DIGITS, ALGORITHM);
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Required TOTP HMAC algorithm unavailable: " + ALGORITHM, ex);
        }
    }

    byte[] generateSecretBytes() {
        byte[] secret = new byte[SECRET_BYTES];
        RANDOM.nextBytes(secret);
        return secret;
    }

    String buildOtpAuthUri(String issuer, String accountEmail, byte[] secretBytes) {
        String encodedIssuer = urlEncode(issuer);
        String encodedLabel = encodedIssuer + ":" + urlEncode(accountEmail);
        String secretBase32 = Base32Codec.encodeNoPadding(secretBytes);
        return "otpauth://totp/" + encodedLabel
                + "?secret=" + secretBase32
                + "&issuer=" + encodedIssuer
                + "&algorithm=SHA1"
                + "&digits=" + DIGITS
                + "&period=" + PERIOD.toSeconds();
    }

    /**
     * Verifies a 6-digit OTP code within {@code +/- 1} time step and returns the exact
     * matched RFC 6238 step counter (for atomic replay prevention).
     */
    OptionalLong verifyCode(byte[] secretBytes, String rawCode, Instant now) {
        if (secretBytes == null || rawCode == null) {
            return OptionalLong.empty();
        }
        String normalized = rawCode.trim();
        if (!SIX_DIGITS.matcher(normalized).matches()) {
            return OptionalLong.empty();
        }

        SecretKeySpec key = new SecretKeySpec(secretBytes, ALGORITHM);
        byte[] supplied = normalized.getBytes(StandardCharsets.US_ASCII);
        long currentStep = Math.floorDiv(now.getEpochSecond(), PERIOD.toSeconds());

        long matchedStep = Long.MIN_VALUE;
        for (long delta = -MAX_SKEW_STEPS; delta <= MAX_SKEW_STEPS; delta++) {
            long candidateStep = currentStep + delta;
            Instant candidateInstant = Instant.ofEpochSecond(candidateStep * PERIOD.toSeconds());
            try {
                String expected = generator.generateOneTimePasswordString(key, candidateInstant);
                if (MessageDigest.isEqual(supplied, expected.getBytes(StandardCharsets.US_ASCII))) {
                    matchedStep = candidateStep;
                }
            } catch (InvalidKeyException ex) {
                throw new IllegalStateException("Invalid TOTP key material.", ex);
            }
        }
        return matchedStep == Long.MIN_VALUE ? OptionalLong.empty() : OptionalLong.of(matchedStep);
    }

    /**
     * Generates the current 6-digit code strictly for isolated integration tests.
     */
    String generateCodeAt(byte[] secretBytes, Instant instant) {
        try {
            return generator.generateOneTimePasswordString(new SecretKeySpec(secretBytes, ALGORITHM), instant);
        } catch (InvalidKeyException ex) {
            throw new IllegalStateException("Invalid TOTP key material.", ex);
        }
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}

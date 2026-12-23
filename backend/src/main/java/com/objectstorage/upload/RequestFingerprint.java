package com.objectstorage.upload;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Computes an unambiguous SHA-256 request fingerprint for upload idempotency using
 * length-prefixed encoding ({@code <len>:<value>}), eliminating delimiter-collision attacks.
 *
 * Limitation: when {@code expectedSha256Hex} is omitted by the client, this fingerprint guarantees
 * matching normalized metadata only — it cannot prove identical file byte payloads.
 */
final class RequestFingerprint {

    private RequestFingerprint() {
    }

    static String compute(UploadMode mode,
                          UUID targetFileId,
                          String normalizedFilename,
                          long expectedSizeBytes,
                          DuplicatePolicy duplicatePolicy,
                          String expectedSha256Hex) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            appendField(md, mode.name());
            appendField(md, targetFileId != null ? targetFileId.toString() : "");
            appendField(md, normalizedFilename != null ? normalizedFilename : "");
            appendField(md, Long.toString(expectedSizeBytes));
            appendField(md, duplicatePolicy.name());
            appendField(md, expectedSha256Hex != null ? expectedSha256Hex : "");
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable in JDK 21", ex);
        }
    }

    private static void appendField(MessageDigest md, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        String prefix = bytes.length + ":";
        md.update(prefix.getBytes(StandardCharsets.US_ASCII));
        md.update(bytes);
    }
}

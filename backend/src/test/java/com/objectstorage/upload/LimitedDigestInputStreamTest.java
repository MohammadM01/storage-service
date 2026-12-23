package com.objectstorage.upload;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LimitedDigestInputStreamTest {

    @Test
    void shouldCountExactBytesAndComputeMatchingSha256() throws Exception {
        byte[] payload = "streaming-object-storage-check".getBytes(StandardCharsets.UTF_8);
        byte[] expectedDigest = MessageDigest.getInstance("SHA-256").digest(payload);

        try (LimitedDigestInputStream in = new LimitedDigestInputStream(
                new ByteArrayInputStream(payload), payload.length)) {
            byte[] read = in.readAllBytes();
            assertEquals(payload.length, read.length);
            assertEquals(payload.length, in.bytesRead());
            assertFalse(in.isLimitExceeded());
            assertEquals(HexFormat.of().formatHex(expectedDigest), in.sha256Hex());
            assertEquals(Base64.getEncoder().encodeToString(expectedDigest), in.sha256Base64());
        }
    }

    @Test
    void shouldAbortImmediatelyWhenStreamExceedsConfiguredLimit() {
        byte[] payload = "0123456789ABCDEF".getBytes(StandardCharsets.US_ASCII);
        LimitedDigestInputStream in = new LimitedDigestInputStream(new ByteArrayInputStream(payload), 8L);

        assertThrows(LimitedDigestInputStream.StreamLimitExceededException.class, in::readAllBytes);
        assertTrue(in.isLimitExceeded());
    }
}

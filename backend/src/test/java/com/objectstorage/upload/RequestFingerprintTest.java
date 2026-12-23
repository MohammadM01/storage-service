package com.objectstorage.upload;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestFingerprintTest {

    @Test
    void shouldBeDeterministic64CharLowercaseHexAndResistDelimiterCollisions() {
        String a = RequestFingerprint.compute(
                UploadMode.SIMPLE, null, "ab|c", 100L, DuplicatePolicy.KEEP_BOTH, null);
        String aRepeat = RequestFingerprint.compute(
                UploadMode.SIMPLE, null, "ab|c", 100L, DuplicatePolicy.KEEP_BOTH, null);
        String b = RequestFingerprint.compute(
                UploadMode.SIMPLE, null, "a|bc", 100L, DuplicatePolicy.KEEP_BOTH, null);

        assertEquals(64, a.length());
        assertTrue(a.matches("^[0-9a-f]{64}$"));
        assertEquals(a, aRepeat);
        assertNotEquals(a, b);
    }

    @Test
    void shouldChangeWhenChecksumOrPolicyChanges() {
        String base = RequestFingerprint.compute(
                UploadMode.SIMPLE, null, "doc.pdf", 500L, DuplicatePolicy.KEEP_BOTH, null);
        String diffPolicy = RequestFingerprint.compute(
                UploadMode.SIMPLE, null, "doc.pdf", 500L, DuplicatePolicy.CANCEL, null);
        String withSha = RequestFingerprint.compute(
                UploadMode.SIMPLE, null, "doc.pdf", 500L, DuplicatePolicy.KEEP_BOTH, "a".repeat(64));

        assertNotEquals(base, diffPolicy);
        assertNotEquals(base, withSha);
    }
}

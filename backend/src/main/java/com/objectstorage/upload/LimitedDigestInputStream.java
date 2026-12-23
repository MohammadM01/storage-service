package com.objectstorage.upload;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Streaming wrapper that counts exact bytes read, computes SHA-256 incrementally without
 * buffering the whole file in memory, and aborts immediately if stream exceeds {@code maxBytes}.
 */
public final class LimitedDigestInputStream extends FilterInputStream {

    private final long maxBytes;
    private final MessageDigest digest;
    private long bytesRead;
    private boolean limitExceeded;

    public LimitedDigestInputStream(InputStream delegate, long maxBytes) {
        super(Objects.requireNonNull(delegate, "delegate must not be null"));
        if (maxBytes <= 0L) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        this.maxBytes = maxBytes;
        try {
            this.digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable in JDK 21", ex);
        }
    }

    @Override
    public int read() throws IOException {
        int b = super.read();
        if (b != -1) {
            recordBytes(1);
            digest.update((byte) b);
        }
        return b;
    }

    @Override
    public int read(byte[] buf, int off, int len) throws IOException {
        int n = super.read(buf, off, len);
        if (n > 0) {
            recordBytes(n);
            digest.update(buf, off, n);
        }
        return n;
    }

    private void recordBytes(int count) throws IOException {
        if (bytesRead + count > maxBytes) {
            limitExceeded = true;
            throw new StreamLimitExceededException("Stream exceeded expected byte limit of " + maxBytes);
        }
        bytesRead += count;
    }

    public long bytesRead() {
        return bytesRead;
    }

    public boolean isLimitExceeded() {
        return limitExceeded;
    }

    public byte[] digestBytes() {
        // Clone safely if called once at end; MessageDigest.digest() resets internal state.
        try {
            return ((MessageDigest) digest.clone()).digest();
        } catch (CloneNotSupportedException ex) {
            return digest.digest();
        }
    }

    public String sha256Hex() {
        return HexFormat.of().formatHex(digestBytes());
    }

    public String sha256Base64() {
        return Base64.getEncoder().encodeToString(digestBytes());
    }

    public static final class StreamLimitExceededException extends IOException {
        public StreamLimitExceededException(String message) {
            super(message);
        }
    }
}

package com.objectstorage.upload;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded, strictly ephemeral local disk spool allowing multipart SHA-256 verification, deep
 * format inspection (OOXML/images), and immediate ClamAV scanning to share ONE remote object
 * GET stream without loading large files into JVM heap.
 *
 * Security & reliability invariants:
 * - Zero dependency on persistent disk: any retry, crash recovery, or worker mismatch falls
 *   back transparently to streaming {@code ObjectStoragePort.getObject(...)}.
 * - Enforces both per-file cap ({@code 64 MiB}) and global in-flight spool byte budget
 *   ({@code 256 MiB}) atomically using {@link AtomicLong}.
 * - Binds every handle strictly to {@code (versionId, objectKey, sizeBytes, sha256Hex)}.
 * - Owner-only file permissions on POSIX filesystems; guaranteed deletion on {@link SpoolHandle#close()}.
 * - Cleans up any stale {@code obstrix-verify-*.bin} files on startup after hard crashes.
 */
@Component
public class VerifiedObjectSpool {

    private static final Logger log = LoggerFactory.getLogger(VerifiedObjectSpool.class);

    static final String TEMP_PREFIX = "obstrix-verify-";
    static final String TEMP_SUFFIX = ".bin";
    static final long DEFAULT_MAX_FILE_BYTES = 64L * 1024L * 1024L;
    static final long DEFAULT_MAX_TOTAL_BYTES = 256L * 1024L * 1024L;

    private final long maxFileBytes;
    private final long maxTotalBytes;
    private final Path tempDir;
    private final AtomicLong activeSpoolBytes = new AtomicLong(0L);

    public VerifiedObjectSpool() {
        this(DEFAULT_MAX_FILE_BYTES, DEFAULT_MAX_TOTAL_BYTES,
                Path.of(System.getProperty("java.io.tmpdir")));
    }

    VerifiedObjectSpool(long maxFileBytes, long maxTotalBytes, Path tempDir) {
        this.maxFileBytes = maxFileBytes;
        this.maxTotalBytes = maxTotalBytes;
        this.tempDir = Objects.requireNonNull(tempDir, "tempDir must not be null");
        cleanupStaleTempFiles();
    }

    /**
     * Attempts to reserve capacity and allocate an ephemeral private temp file for a single
     * object stream. Returns {@code null} when the file exceeds {@code maxFileBytes}, total
     * active spool budget is saturated, or the filesystem cannot create a temp file — callers
     * then fall back seamlessly to pure streaming.
     */
    public SpoolHandle tryAllocate(long expectedSizeBytes, UUID versionId, String objectKey) {
        if (expectedSizeBytes <= 0L || expectedSizeBytes > maxFileBytes || objectKey == null || objectKey.isBlank()) {
            return null;
        }
        if (!tryReserveBytes(expectedSizeBytes)) {
            return null;
        }
        Path file = null;
        try {
            if (isPosixSupported()) {
                Set<PosixFilePermission> perms = PosixFilePermissions.fromString("rw-------");
                file = Files.createTempFile(tempDir, TEMP_PREFIX, TEMP_SUFFIX,
                        PosixFilePermissions.asFileAttribute(perms));
            } else {
                file = Files.createTempFile(tempDir, TEMP_PREFIX, TEMP_SUFFIX);
            }
            return new SpoolHandle(file, expectedSizeBytes, versionId, objectKey, this);
        } catch (IOException | UnsupportedOperationException ex) {
            releaseBytes(expectedSizeBytes);
            if (file != null) {
                deleteQuietly(file);
            }
            log.warn("Unable to allocate verification spool file; falling back to streaming (ex={})",
                    ex.getClass().getSimpleName());
            return null;
        }
    }

    public long activeBytes() {
        return activeSpoolBytes.get();
    }

    public long maxFileBytes() {
        return maxFileBytes;
    }

    private boolean tryReserveBytes(long size) {
        while (true) {
            long current = activeSpoolBytes.get();
            long next = current + size;
            if (next < current || next > maxTotalBytes) {
                return false;
            }
            if (activeSpoolBytes.compareAndSet(current, next)) {
                return true;
            }
        }
    }

    private void releaseBytes(long size) {
        activeSpoolBytes.addAndGet(-size);
    }

    private void cleanupStaleTempFiles() {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(tempDir, TEMP_PREFIX + "*" + TEMP_SUFFIX)) {
            int removed = 0;
            for (Path p : stream) {
                if (deleteQuietly(p)) {
                    removed++;
                }
            }
            if (removed > 0) {
                log.info("Cleaned up {} stale verification spool temp file(s)", removed);
            }
        } catch (IOException ignored) {
            // Best-effort startup hygiene only.
        }
    }

    private boolean isPosixSupported() {
        try {
            return tempDir.getFileSystem().supportedFileAttributeViews().contains("posix");
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private static boolean deleteQuietly(Path path) {
        try {
            return Files.deleteIfExists(path);
        } catch (IOException ex) {
            log.warn("Failed to delete verification spool file (ex={})", ex.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Auto-closeable ephemeral spool binding content bytes to immutable object identity + SHA-256.
     */
    public static final class SpoolHandle implements AutoCloseable {
        private final Path path;
        private final long reservedSizeBytes;
        private final UUID versionId;
        private final String objectKey;
        private final VerifiedObjectSpool owner;
        private volatile String verifiedSha256Hex;
        private volatile long actualBytes;
        private volatile boolean closed;

        private SpoolHandle(Path path, long reservedSizeBytes, UUID versionId, String objectKey, VerifiedObjectSpool owner) {
            this.path = path;
            this.reservedSizeBytes = reservedSizeBytes;
            this.versionId = versionId;
            this.objectKey = objectKey;
            this.owner = owner;
        }

        public Path path() {
            return path;
        }

        public void markVerified(String sha256Hex, long totalBytes) {
            this.verifiedSha256Hex = sha256Hex;
            this.actualBytes = totalBytes;
        }

        public boolean matchesIdentity(UUID expectedVersionId, String expectedObjectKey,
                                       long expectedSizeBytes, String expectedSha256Hex) {
            return !closed
                    && verifiedSha256Hex != null
                    && actualBytes == expectedSizeBytes
                    && Objects.equals(versionId, expectedVersionId)
                    && Objects.equals(objectKey, expectedObjectKey)
                    && Objects.equals(verifiedSha256Hex, expectedSha256Hex)
                    && Files.isRegularFile(path);
        }

        public InputStream openInputStream() throws IOException {
            if (closed) {
                throw new IOException("Spool handle already closed");
            }
            return Files.newInputStream(path);
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
            }
            deleteQuietly(path);
            owner.releaseBytes(reservedSizeBytes);
        }
    }
}

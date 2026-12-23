package com.objectstorage.common.validation;

import com.objectstorage.common.exception.ApiException;
import org.apache.tika.Tika;
import org.springframework.http.HttpStatus;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Streaming-friendly content validator enforcing the approved 10-type allow-list:
 * PDF, TXT, CSV, PNG, JPG/JPEG, WEBP, DOCX, XLSX, PPTX, MP4.
 *
 * Combines:
 * - Extension allow-list & declared MIME consistency checks
 * - Apache Tika core magic-byte detection (bytes only, never trusting filenames)
 * - Explicit executable/script/active-markup rejection (MZ, ELF, Mach-O, Java class, shebang, HTML/SVG/XML/JS)
 * - Bounded image dimension & decoded-pixel validation (PNG, JPEG, WEBP) without decoding pixels
 * - Bounded OOXML internal archive validation (DOCX, XLSX, PPTX) against generic ZIPs, zip bombs,
 *   zip-slip, cross-type spoofing, macros, nested archives, and XXE directives
 *
 * Never buffers entire files or invokes unsafe document parsers.
 */
public final class ContentTypeValidator {

    private static final Tika TIKA_DETECTOR = new Tika();

    private static final Map<String, String> EXTENSION_TO_MIME = Map.ofEntries(
            Map.entry("pdf", "application/pdf"),
            Map.entry("txt", "text/plain"),
            Map.entry("csv", "text/csv"),
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("webp", "image/webp"),
            Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry("mp4", "video/mp4")
    );

    private static final Set<String> OOXML_EXTENSIONS = Set.of("docx", "xlsx", "pptx");
    private static final Set<String> IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "webp");
    private static final Set<String> TEXT_EXTENSIONS = Set.of("txt", "csv");

    private static final Set<String> DISALLOWED_TIKA_MIMES = Set.of(
            "application/x-msdownload",
            "application/x-dosexec",
            "application/x-executable",
            "application/x-elf",
            "application/x-sharedlib",
            "application/x-mach-binary",
            "application/x-sh",
            "application/x-shellscript",
            "application/x-csh",
            "application/x-bat",
            "application/x-msi",
            "application/x-php",
            "application/javascript",
            "text/javascript",
            "text/html",
            "application/xhtml+xml",
            "image/svg+xml",
            "application/java-archive",
            "application/java-vm",
            "application/x-java-archive",
            "application/x-ole-storage",
            "application/x-ms-shortcut",
            "application/x-gzip",
            "application/x-bzip2",
            "application/x-xz",
            "application/x-7z-compressed",
            "application/x-rar-compressed",
            "application/x-tar"
    );

    private ContentTypeValidator() {
    }

    /**
     * Validates extension allow-list and declared MIME consistency upfront (before DB writes,
     * quota reservation, or external multipart session creation).
     *
     * @return the canonical MIME type for the allowed extension
     */
    public static String validateDeclaration(String sanitizedFilename, String declaredContentType) {
        String ext = FilenameSanitizer.extensionOf(sanitizedFilename);
        String canonicalMime = EXTENSION_TO_MIME.get(ext);
        if (canonicalMime == null) {
            throw unsupported("File type is not supported.");
        }
        if (declaredContentType != null && !declaredContentType.isBlank()) {
            String normalizedDeclared = declaredContentType.split(";")[0].trim().toLowerCase(Locale.ROOT);
            if (!"application/octet-stream".equals(normalizedDeclared)
                    && !normalizedDeclared.equals(canonicalMime)
                    && !(OOXML_EXTENSIONS.contains(ext) && "application/zip".equals(normalizedDeclared))
                    && !("csv".equals(ext) && "text/plain".equals(normalizedDeclared))) {
                throw unsupported("Declared content type does not match file content.");
            }
        }
        return canonicalMime;
    }

    /**
     * Validates extension allow-list, declared MIME, Apache Tika magic bytes, executable/script
     * signatures, MP4 brand structure, and image header dimensions from a bounded header buffer.
     *
     * @return the canonical server-validated MIME type
     */
    public static String validate(String sanitizedFilename, String declaredContentType, byte[] header, int headerLen) {
        String ext = FilenameSanitizer.extensionOf(sanitizedFilename);
        String canonicalMime = validateDeclaration(sanitizedFilename, declaredContentType);
        if (headerLen <= 0) {
            throw unsupported("Empty file content cannot be validated.");
        }
        if (looksExecutable(header, headerLen)) {
            throw unsupported("Executable or script content is not allowed.");
        }

        // Byte-only Tika magic detection (never passes filename so spoofed extensions cannot mislead).
        byte[] sample = headerLen == header.length ? header : Arrays.copyOf(header, headerLen);
        String detectedMime = TIKA_DETECTOR.detect(sample).toLowerCase(Locale.ROOT);
        if (DISALLOWED_TIKA_MIMES.contains(detectedMime)) {
            throw unsupported("Detected file content is not allowed.");
        }

        boolean matches = switch (ext) {
            case "pdf" -> startsWith(header, headerLen, new byte[]{'%', 'P', 'D', 'F', '-'})
                    && isCompatibleTikaMime(ext, detectedMime);
            case "png" -> startsWith(header, headerLen,
                    new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A})
                    && isCompatibleTikaMime(ext, detectedMime);
            case "jpg", "jpeg" -> headerLen >= 3
                    && (header[0] & 0xFF) == 0xFF
                    && (header[1] & 0xFF) == 0xD8
                    && (header[2] & 0xFF) == 0xFF
                    && isCompatibleTikaMime(ext, detectedMime);
            case "webp" -> headerLen >= 12
                    && header[0] == 'R' && header[1] == 'I' && header[2] == 'F' && header[3] == 'F'
                    && header[8] == 'W' && header[9] == 'E' && header[10] == 'B' && header[11] == 'P'
                    && isCompatibleTikaMime(ext, detectedMime);
            case "mp4" -> isMp4Container(header, headerLen)
                    && isCompatibleTikaMime(ext, detectedMime);
            case "docx", "xlsx", "pptx" -> isZipContainer(header, headerLen)
                    && isCompatibleTikaMime(ext, detectedMime);
            case "txt", "csv" -> isSafeTextHeader(header, headerLen)
                    && isCompatibleTikaMime(ext, detectedMime);
            default -> false;
        };

        if (!matches) {
            throw unsupported("File content does not match the allowed file type.");
        }

        if (IMAGE_EXTENSIONS.contains(ext)) {
            // Fast-fail oversized PNG/WEBP/JPEG images whose frame header fits inside the peek buffer.
            ImageDimensionValidator.validateHeaderIfPresent(ext, sample, headerLen);
        }

        return canonicalMime;
    }

    /**
     * Returns {@code true} for formats requiring bounded full-stream structural/metadata inspection
     * before activation (OOXML archives and raster images).
     */
    public static boolean requiresDeepStreamValidation(String sanitizedFilename) {
        String ext = FilenameSanitizer.extensionOf(sanitizedFilename);
        return OOXML_EXTENSIONS.contains(ext) || IMAGE_EXTENSIONS.contains(ext);
    }

    public static boolean isTextFile(String sanitizedFilename) {
        return TEXT_EXTENSIONS.contains(FilenameSanitizer.extensionOf(sanitizedFilename));
    }

    public static boolean containsNullByte(byte[] buffer, int len) {
        for (int i = 0; i < len; i++) {
            if (buffer[i] == 0x00) {
                return true;
            }
        }
        return false;
    }

    /**
     * Performs bounded structural/metadata validation from a stream without loading the entire
     * file into memory or decoding raster pixels.
     */
    public static void validateStreamContent(String sanitizedFilename, InputStream inputStream, boolean isMultipart) {
        String ext = FilenameSanitizer.extensionOf(sanitizedFilename);
        if (OOXML_EXTENSIONS.contains(ext)) {
            long maxUncompressed = isMultipart
                    ? OoxmlArchiveValidator.MAX_MULTIPART_TOTAL_UNCOMPRESSED_BYTES
                    : OoxmlArchiveValidator.MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES;
            OoxmlArchiveValidator.validate(ext, inputStream, maxUncompressed);
        } else if (IMAGE_EXTENSIONS.contains(ext)) {
            ImageDimensionValidator.validateStream(ext, inputStream);
        }
    }

    /**
     * Returns the canonical MIME type for an allowed extension, or {@code application/octet-stream}
     * if unknown (never falls back to disallowed types like {@code application/zip} or {@code json}).
     */
    public static String canonicalMimeOrOctetStream(String sanitizedFilename) {
        return EXTENSION_TO_MIME.getOrDefault(
                FilenameSanitizer.extensionOf(sanitizedFilename), "application/octet-stream");
    }

    private static boolean isCompatibleTikaMime(String ext, String detectedMime) {
        if (detectedMime == null || detectedMime.isBlank()
                || "application/octet-stream".equals(detectedMime)) {
            // Allow octet-stream only when explicit magic-byte checks already passed.
            return true;
        }
        return switch (ext) {
            case "pdf" -> "application/pdf".equals(detectedMime);
            case "png" -> "image/png".equals(detectedMime);
            case "jpg", "jpeg" -> "image/jpeg".equals(detectedMime);
            case "webp" -> "image/webp".equals(detectedMime);
            case "mp4" -> "video/mp4".equals(detectedMime)
                    || "video/quicktime".equals(detectedMime)
                    || "application/mp4".equals(detectedMime)
                    || "audio/mp4".equals(detectedMime);
            case "docx" -> "application/zip".equals(detectedMime)
                    || "application/x-tika-ooxml".equals(detectedMime)
                    || "application/vnd.openxmlformats-officedocument.wordprocessingml.document".equals(detectedMime);
            case "xlsx" -> "application/zip".equals(detectedMime)
                    || "application/x-tika-ooxml".equals(detectedMime)
                    || "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet".equals(detectedMime);
            case "pptx" -> "application/zip".equals(detectedMime)
                    || "application/x-tika-ooxml".equals(detectedMime)
                    || "application/vnd.openxmlformats-officedocument.presentationml.presentation".equals(detectedMime);
            case "txt" -> detectedMime.startsWith("text/plain");
            case "csv" -> detectedMime.startsWith("text/plain") || detectedMime.startsWith("text/csv");
            default -> false;
        };
    }

    private static boolean isMp4Container(byte[] h, int len) {
        if (len < 12) {
            return false;
        }
        if (h[4] != 'f' || h[5] != 't' || h[6] != 'y' || h[7] != 'p') {
            return false;
        }
        // Box size (uint32 BE) must be at least 12 bytes (or 1 for extended size).
        long boxSize = ((long) (h[0] & 0xFF) << 24)
                | ((long) (h[1] & 0xFF) << 16)
                | ((long) (h[2] & 0xFF) << 8)
                | (h[3] & 0xFFL);
        if (boxSize != 1L && boxSize < 12L) {
            return false;
        }
        // Major brand at bytes 8..11 must be printable ASCII (ISO BMFF 4CC).
        for (int i = 8; i < 12; i++) {
            int b = h[i] & 0xFF;
            if (b < 0x20 || b > 0x7E) {
                return false;
            }
        }
        return true;
    }

    private static boolean looksExecutable(byte[] h, int len) {
        // PE/DOS MZ, ELF, Mach-O (32/64 BE/LE), Java class, shebang, LNK
        if (len >= 2 && h[0] == 'M' && h[1] == 'Z') {
            return true;
        }
        if (len >= 4 && h[0] == 0x7F && h[1] == 'E' && h[2] == 'L' && h[3] == 'F') {
            return true;
        }
        if (len >= 2 && h[0] == '#' && h[1] == '!') {
            return true;
        }
        if (len >= 4
                && (h[0] & 0xFF) == 0xCA && (h[1] & 0xFF) == 0xFE
                && (h[2] & 0xFF) == 0xBA && (h[3] & 0xFF) == 0xBE) {
            return true;
        }
        if (len >= 4
                && (h[0] & 0xFF) == 0xFE && (h[1] & 0xFF) == 0xED && (h[2] & 0xFF) == 0xFA
                && ((h[3] & 0xFF) == 0xCE || (h[3] & 0xFF) == 0xCF)) {
            return true;
        }
        if (len >= 4
                && ((h[0] & 0xFF) == 0xCE || (h[0] & 0xFF) == 0xCF)
                && (h[1] & 0xFF) == 0xFA && (h[2] & 0xFF) == 0xED && (h[3] & 0xFF) == 0xFE) {
            return true;
        }
        // Windows shortcut (.lnk) CLSID header
        if (len >= 4 && h[0] == 0x4C && h[1] == 0x00 && h[2] == 0x00 && h[3] == 0x00) {
            return true;
        }
        return false;
    }

    private static boolean isZipContainer(byte[] h, int len) {
        return len >= 4
                && h[0] == 'P' && h[1] == 'K'
                && ((h[2] == 0x03 && h[3] == 0x04) || (h[2] == 0x05 && h[3] == 0x06));
    }

    private static boolean isSafeTextHeader(byte[] h, int len) {
        if (containsNullByte(h, len)) {
            return false;
        }
        String sample = new String(h, 0, Math.min(len, 512), StandardCharsets.UTF_8)
                .trim().toLowerCase(Locale.ROOT);
        // Strip optional UTF-8 BOM before checking active markup prefixes.
        if (sample.startsWith("\uFEFF")) {
            sample = sample.substring(1).trim();
        }
        return !sample.startsWith("<!doctype html")
                && !sample.startsWith("<html")
                && !sample.startsWith("<script")
                && !sample.startsWith("<svg")
                && !sample.startsWith("<?xml");
    }

    private static boolean startsWith(byte[] h, int len, byte[] prefix) {
        if (len < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (h[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static ApiException unsupported(String detail) {
        return new ApiException(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "unsupported-media-type",
                "Unsupported File Type",
                detail,
                "UNSUPPORTED_MEDIA_TYPE");
    }
}

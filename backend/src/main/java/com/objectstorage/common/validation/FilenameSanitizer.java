package com.objectstorage.common.validation;

import com.objectstorage.common.exception.ApiException;
import org.springframework.http.HttpStatus;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * Sanitizes client-supplied upload filenames for metadata display only.
 * Original filenames are NEVER used as object storage keys or filesystem paths.
 */
public final class FilenameSanitizer {

    public static final int MAX_LENGTH = 255;

    private static final Set<String> RESERVED_WINDOWS_NAMES = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    );

    private FilenameSanitizer() {
    }

    /**
     * Decodes percent-encoded header values and validates/rejects unsafe traversal or control chars.
     */
    public static String decodeAndValidate(String rawHeader) {
        if (rawHeader == null || rawHeader.isBlank()) {
            throw invalidFilename("Upload filename header is required.");
        }
        String decoded;
        try {
            decoded = URLDecoder.decode(rawHeader, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw invalidFilename("Upload filename header contains invalid encoding.");
        }
        return validate(decoded);
    }

    public static String validate(String rawName) {
        if (rawName == null) {
            throw invalidFilename("Filename is required.");
        }
        // Reject path separators, parent traversal, null bytes, and ASCII control characters upfront.
        if (rawName.contains("/") || rawName.contains("\\") || rawName.contains("..")) {
            throw invalidFilename("Filename must not contain path separators or traversal sequences.");
        }
        for (int i = 0; i < rawName.length(); i++) {
            char ch = rawName.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw invalidFilename("Filename must not contain control characters.");
            }
        }
        String trimmed = rawName.trim();
        if (trimmed.isEmpty() || ".".equals(trimmed) || "..".equals(trimmed)) {
            throw invalidFilename("Filename must not be empty.");
        }
        if (trimmed.length() > MAX_LENGTH) {
            throw invalidFilename("Filename must not exceed " + MAX_LENGTH + " characters.");
        }
        String baseName = baseNameWithoutExtension(trimmed).toUpperCase(Locale.ROOT);
        if (RESERVED_WINDOWS_NAMES.contains(baseName)) {
            throw invalidFilename("Filename uses a reserved system name.");
        }
        return trimmed;
    }

    public static String extensionOf(String sanitizedName) {
        int dot = sanitizedName.lastIndexOf('.');
        if (dot <= 0 || dot == sanitizedName.length() - 1) {
            return "";
        }
        return sanitizedName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static String appendNumericSuffix(String sanitizedName, int suffix) {
        int dot = sanitizedName.lastIndexOf('.');
        String tag = " (" + suffix + ")";
        if (dot <= 0) {
            String candidate = truncateBase(sanitizedName, MAX_LENGTH - tag.length());
            return candidate + tag;
        }
        String base = sanitizedName.substring(0, dot);
        String ext = sanitizedName.substring(dot);
        int maxBase = MAX_LENGTH - tag.length() - ext.length();
        return truncateBase(base, Math.max(1, maxBase)) + tag + ext;
    }

    /**
     * Produces an ASCII fallback filename for Content-Disposition alongside UTF-8 filename*.
     */
    public static String asciiFallback(String sanitizedName) {
        StringBuilder sb = new StringBuilder(sanitizedName.length());
        for (int i = 0; i < sanitizedName.length(); i++) {
            char c = sanitizedName.charAt(i);
            if (c >= 0x20 && c <= 0x7E && c != '"' && c != '\\' && c != ';') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String out = sb.toString().trim();
        return out.isEmpty() ? "download" : out;
    }

    private static String baseNameWithoutExtension(String name) {
        int dot = name.indexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String truncateBase(String s, int maxLen) {
        return s.length() <= maxLen ? s : s.substring(0, maxLen).trim();
    }

    private static ApiException invalidFilename(String message) {
        return new ApiException(
                HttpStatus.BAD_REQUEST, "invalid-filename", "Invalid Filename", message, "INVALID_FILENAME");
    }
}

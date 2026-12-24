package com.objectstorage.common.validation;

import com.objectstorage.common.exception.ApiException;
import org.springframework.http.HttpStatus;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Authoritative validator for untrusted client-supplied relative directory paths during
 * recursive folder uploads (Phase 14).
 *
 * <p>Rejects absolute paths, drive letters, UNC paths, backslashes, traversal segments
 * ({@code .} / {@code ..}), null bytes, control characters, empty segments, segment length
 * violations, and paths exceeding configured maximum depth. Applies Unicode NFC normalization.
 */
public final class RelativePathValidator {

    private static final Pattern DRIVE_LETTER_PREFIX = Pattern.compile("^[A-Za-z]:.*");

    private RelativePathValidator() {
    }

    public record ValidatedRelativePath(
            List<String> displaySegments,
            List<String> normalizedSegments,
            String canonicalDisplayPath,
            String canonicalNormalizedPath
    ) {
        public int depth() {
            return displaySegments.size();
        }
    }

    public static ValidatedRelativePath validate(String rawPath, int maxDepth) {
        if (rawPath == null || rawPath.isBlank()) {
            throw invalidPath("Relative folder path is required.");
        }
        String nfc = Normalizer.normalize(rawPath, Normalizer.Form.NFC);
        for (int i = 0; i < nfc.length(); i++) {
            char ch = nfc.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw invalidPath("Relative folder path must not contain control characters.");
            }
        }
        if (nfc.startsWith("/") || nfc.startsWith("\\")) {
            throw invalidPath("Absolute paths are not allowed.");
        }
        if (nfc.contains("\\")) {
            throw invalidPath("Backslash path separators are not allowed in relative paths.");
        }
        if (DRIVE_LETTER_PREFIX.matcher(nfc).matches()) {
            throw invalidPath("Drive-letter and Windows absolute paths are not allowed.");
        }
        if (nfc.endsWith("/")) {
            throw invalidPath("Relative folder path must not have a trailing slash.");
        }

        String[] rawSegments = nfc.split("/", -1);
        if (rawSegments.length == 0) {
            throw invalidPath("Relative folder path is empty.");
        }
        if (rawSegments.length > maxDepth) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "folder-depth-exceeded",
                    "Maximum Folder Depth Exceeded",
                    "Folder hierarchy exceeds the maximum depth of " + maxDepth + " levels.",
                    "FOLDER_DEPTH_EXCEEDED");
        }

        List<String> display = new ArrayList<>(rawSegments.length);
        List<String> normalized = new ArrayList<>(rawSegments.length);
        for (String seg : rawSegments) {
            if (seg.isEmpty()) {
                throw invalidPath("Relative folder path must not contain empty segments.");
            }
            var validated = FolderNameValidator.validate(seg);
            display.add(validated.displayName());
            normalized.add(validated.normalizedName());
        }

        String canonicalDisplay = String.join("/", display);
        String canonicalNormalized = String.join("/", normalized).toLowerCase(Locale.ROOT);
        return new ValidatedRelativePath(display, normalized, canonicalDisplay, canonicalNormalized);
    }

    private static ApiException invalidPath(String message) {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "invalid-folder-path",
                "Invalid Folder Path",
                message,
                "INVALID_FOLDER_PATH");
    }
}


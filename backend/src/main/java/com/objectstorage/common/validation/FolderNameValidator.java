package com.objectstorage.common.validation;

import com.objectstorage.common.exception.ApiException;
import org.springframework.http.HttpStatus;

import java.text.Normalizer;
import java.util.Locale;

/**
 * Validates and normalizes folder names using Unicode NFC normalization while preserving
 * display capitalization. Rejects path separators, traversal sequences, null bytes,
 * control characters, "." and "..".
 */
public final class FolderNameValidator {

    public static final int MAX_LENGTH = 255;

    private FolderNameValidator() {
    }

    public record ValidatedFolderName(String displayName, String normalizedName) {
    }

    public static ValidatedFolderName validate(String rawName) {
        if (rawName == null) {
            throw invalidFolderName("Folder name is required.");
        }
        String nfc = Normalizer.normalize(rawName, Normalizer.Form.NFC);
        if (nfc.contains("/") || nfc.contains("\\")) {
            throw invalidFolderName("Folder name must not contain path separators.");
        }
        for (int i = 0; i < nfc.length(); i++) {
            char ch = nfc.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw invalidFolderName("Folder name must not contain control characters.");
            }
        }
        String trimmed = nfc.trim();
        if (trimmed.isEmpty() || ".".equals(trimmed) || "..".equals(trimmed)) {
            throw invalidFolderName("Folder name cannot be empty, '.', or '..'.");
        }
        if (trimmed.length() > MAX_LENGTH) {
            throw invalidFolderName("Folder name must not exceed " + MAX_LENGTH + " characters.");
        }
        return new ValidatedFolderName(trimmed, trimmed.toLowerCase(Locale.ROOT));
    }

    public static String appendNumericSuffix(String displayName, int suffix) {
        String tag = " (" + suffix + ")";
        int maxBase = Math.max(1, MAX_LENGTH - tag.length());
        String base = displayName.length() <= maxBase ? displayName : displayName.substring(0, maxBase).trim();
        return base + tag;
    }

    private static ApiException invalidFolderName(String message) {
        return new ApiException(
                HttpStatus.BAD_REQUEST, "invalid-folder-name", "Invalid Folder Name",
                message, "INVALID_FOLDER_NAME");
    }
}

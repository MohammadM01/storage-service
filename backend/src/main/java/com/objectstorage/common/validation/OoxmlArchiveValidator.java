package com.objectstorage.common.validation;

import com.objectstorage.common.exception.ApiException;
import org.springframework.http.HttpStatus;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Bounded streaming validator for Office Open XML archives (DOCX, XLSX, PPTX).
 *
 * Defends against:
 * - Generic ZIP archives masquerading as Office documents
 * - Cross-type OOXML mismatch (e.g., XLSX renamed to DOCX)
 * - Zip-bomb expansion attacks (entry count, per-entry bytes, total bytes, compression ratio)
 * - Zip-slip / path traversal entry names and duplicate entries
 * - Nested archives (recursion limit = 0 inside OOXML)
 * - Embedded macros, executables, scripts, and active markup entries
 * - XML DOCTYPE/ENTITY declarations (XXE) inside {@code [Content_Types].xml}
 *
 * Never extracts entries to disk and never buffers entire archives into heap memory.
 */
public final class OoxmlArchiveValidator {

    public static final int MAX_ENTRIES = 5_000;
    public static final int MAX_ENTRY_NAME_LENGTH = 512;
    public static final long MAX_ENTRY_UNCOMPRESSED_BYTES = 100L * 1024L * 1024L; // 100 MiB
    public static final long MAX_SIMPLE_TOTAL_UNCOMPRESSED_BYTES = 512L * 1024L * 1024L; // 512 MiB
    public static final long MAX_MULTIPART_TOTAL_UNCOMPRESSED_BYTES = 1_200L * 1024L * 1024L; // ~1.2 GiB
    public static final long MAX_COMPRESSION_RATIO = 100L;
    private static final long RATIO_CHECK_MIN_BYTES = 1024L * 1024L; // 1 MiB
    private static final int MAX_CONTENT_TYPES_XML_BYTES = 2 * 1024 * 1024; // 2 MiB
    private static final int STREAM_BUFFER_BYTES = 32 * 1024;

    private static final Set<String> DISALLOWED_NESTED_EXTENSIONS = Set.of(
            "zip", "jar", "war", "ear", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar",
            "docx", "xlsx", "pptx", "docm", "xlsm", "pptm", "odt", "ods", "odp"
    );

    private static final Set<String> DISALLOWED_ACTIVE_EXTENSIONS = Set.of(
            "exe", "dll", "bat", "cmd", "ps1", "sh", "bash", "js", "jse", "vbs", "vbe",
            "wsf", "wsh", "hta", "msi", "msp", "scr", "pif", "com", "class", "lnk",
            "svg", "html", "htm", "php", "py"
    );

    private OoxmlArchiveValidator() {
    }

    public static void validate(String ext, InputStream inputStream, long maxTotalUncompressedBytes) {
        String normalizedExt = ext.toLowerCase(Locale.ROOT);
        String requiredMainPart = switch (normalizedExt) {
            case "docx" -> "word/document.xml";
            case "xlsx" -> "xl/workbook.xml";
            case "pptx" -> "ppt/presentation.xml";
            default -> throw invalidArchive("Unsupported Office archive format.");
        };
        String requiredContentTypeMarker = switch (normalizedExt) {
            case "docx" -> "wordprocessingml.document.main+xml";
            case "xlsx" -> "spreadsheetml.sheet.main+xml";
            case "pptx" -> "presentationml.presentation.main+xml";
            default -> throw invalidArchive("Unsupported Office archive format.");
        };

        CountingInputStream countingRaw = new CountingInputStream(inputStream);
        int entryCount = 0;
        long totalUncompressed = 0L;
        boolean hasContentTypes = false;
        boolean hasRootRels = false;
        boolean hasMainPart = false;
        Set<String> seenNames = new HashSet<>();
        byte[] buffer = new byte[STREAM_BUFFER_BYTES];

        try (ZipInputStream zis = new ZipInputStream(countingRaw, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ENTRIES) {
                    throw invalidArchive("Archive exceeds the maximum allowed entry count.");
                }

                String name = entry.getName();
                validateEntryName(name, seenNames);
                String lowerName = name.toLowerCase(Locale.ROOT);

                if (lowerName.endsWith("vbaproject.bin") || lowerName.endsWith("vbadata.xml")) {
                    throw invalidArchive("Macro-enabled Office content is not allowed.");
                }
                if (!entry.isDirectory()) {
                    String entryExt = extensionOfEntry(lowerName);
                    if (DISALLOWED_NESTED_EXTENSIONS.contains(entryExt)) {
                        throw invalidArchive("Nested archives are not allowed inside Office documents.");
                    }
                    if (DISALLOWED_ACTIVE_EXTENSIONS.contains(entryExt)) {
                        throw invalidArchive("Executable or script entries are not allowed inside Office documents.");
                    }
                }

                // Reject cross-type Office documents masquerading under another OOXML extension.
                if (("word/document.xml".equals(lowerName) && !"docx".equals(normalizedExt))
                        || ("xl/workbook.xml".equals(lowerName) && !"xlsx".equals(normalizedExt))
                        || ("ppt/presentation.xml".equals(lowerName) && !"pptx".equals(normalizedExt))) {
                    throw invalidArchive("Archive contents do not match the declared Office document type.");
                }

                if ("[content_types].xml".equals(lowerName)) {
                    hasContentTypes = true;
                    String xml = readBoundedXml(zis, buffer);
                    validateContentTypesXml(xml, requiredContentTypeMarker);
                    totalUncompressed += xml.getBytes(StandardCharsets.UTF_8).length;
                    checkGlobalLimits(totalUncompressed, countingRaw.bytesRead(), maxTotalUncompressedBytes);
                    zis.closeEntry();
                    continue;
                }
                if ("_rels/.rels".equals(lowerName)) {
                    hasRootRels = true;
                }
                if (requiredMainPart.equals(lowerName)) {
                    hasMainPart = true;
                }

                // Stream entry bytes through a tiny discard buffer (never trusting ZipEntry.getSize()).
                long entryUncompressed = 0L;
                byte[] magic = new byte[8];
                int magicLen = 0;
                int read;
                while ((read = zis.read(buffer)) != -1) {
                    if (magicLen < magic.length) {
                        int copy = Math.min(read, magic.length - magicLen);
                        System.arraycopy(buffer, 0, magic, magicLen, copy);
                        magicLen += copy;
                    }
                    entryUncompressed += read;
                    totalUncompressed += read;
                    if (entryUncompressed > MAX_ENTRY_UNCOMPRESSED_BYTES) {
                        throw invalidArchive("An archive entry exceeds the maximum allowed uncompressed size.");
                    }
                    checkGlobalLimits(totalUncompressed, countingRaw.bytesRead(), maxTotalUncompressedBytes);

                    long entryCompressed = entry.getCompressedSize();
                    if (entryCompressed > 0 && entryUncompressed > RATIO_CHECK_MIN_BYTES
                            && entryUncompressed > entryCompressed * MAX_COMPRESSION_RATIO) {
                        throw invalidArchive("Archive compression ratio exceeds the allowed limit.");
                    }
                }
                if (!entry.isDirectory() && looksLikeNestedArchiveOrExecutable(magic, magicLen)) {
                    throw invalidArchive("Disallowed nested archive or executable content detected inside document.");
                }
                zis.closeEntry();
            }
        } catch (ApiException ex) {
            throw ex;
        } catch (IOException | IllegalArgumentException ex) {
            throw invalidArchive("Office document archive structure is invalid or corrupted.");
        }

        if (entryCount == 0 || !hasContentTypes || !hasRootRels || !hasMainPart) {
            throw invalidArchive("File is not a valid Office Open XML document.");
        }
        checkGlobalLimits(totalUncompressed, countingRaw.bytesRead(), maxTotalUncompressedBytes);
    }

    private static void validateEntryName(String name, Set<String> seenNames) {
        if (name == null || name.isEmpty() || name.length() > MAX_ENTRY_NAME_LENGTH) {
            throw invalidArchive("Archive contains an invalid entry name.");
        }
        if (name.startsWith("/") || name.startsWith("\\") || name.contains("\\")
                || name.contains(":") || name.contains("..")) {
            throw invalidArchive("Archive contains unsafe path traversal entries.");
        }
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw invalidArchive("Archive entry name contains disallowed control characters.");
            }
        }
        String normalized = name.toLowerCase(Locale.ROOT);
        if (!seenNames.add(normalized)) {
            throw invalidArchive("Archive contains duplicate entries.");
        }
    }

    private static String readBoundedXml(ZipInputStream zis, byte[] buffer) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(2048);
        int read;
        int total = 0;
        while ((read = zis.read(buffer)) != -1) {
            total += read;
            if (total > MAX_CONTENT_TYPES_XML_BYTES) {
                throw invalidArchive("Office content manifest exceeds the allowed size.");
            }
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static void validateContentTypesXml(String xml, String requiredMarker) {
        String lower = xml.toLowerCase(Locale.ROOT);
        if (lower.contains("<!doctype") || lower.contains("<!entity")) {
            throw invalidArchive("Office manifest contains disallowed XML entity declarations.");
        }
        if (!lower.contains("<types") || !lower.contains(requiredMarker.toLowerCase(Locale.ROOT))) {
            throw invalidArchive("Office manifest does not match the declared document type.");
        }
    }

    private static void checkGlobalLimits(long totalUncompressed, long totalCompressed, long maxTotalUncompressed) {
        if (totalUncompressed > maxTotalUncompressed) {
            throw invalidArchive("Archive exceeds the maximum allowed uncompressed size.");
        }
        if (totalCompressed > 0 && totalUncompressed > RATIO_CHECK_MIN_BYTES
                && totalUncompressed > totalCompressed * MAX_COMPRESSION_RATIO) {
            throw invalidArchive("Archive compression ratio exceeds the allowed limit.");
        }
    }

    private static boolean looksLikeNestedArchiveOrExecutable(byte[] m, int len) {
        if (len >= 4) {
            // Nested ZIP / JAR / OOXML
            if (m[0] == 'P' && m[1] == 'K'
                    && ((m[2] == 0x03 && m[3] == 0x04) || (m[2] == 0x05 && m[3] == 0x06))) {
                return true;
            }
            // ELF
            if (m[0] == 0x7F && m[1] == 'E' && m[2] == 'L' && m[3] == 'F') {
                return true;
            }
            // RAR / 7z
            if (m[0] == 'R' && m[1] == 'a' && m[2] == 'r' && m[3] == '!') {
                return true;
            }
            if (m[0] == '7' && m[1] == 'z' && (m[2] & 0xFF) == 0xBC && (m[3] & 0xFF) == 0xAF) {
                return true;
            }
            // Java class / Mach-O
            if ((m[0] & 0xFF) == 0xCA && (m[1] & 0xFF) == 0xFE
                    && (m[2] & 0xFF) == 0xBA && (m[3] & 0xFF) == 0xBE) {
                return true;
            }
        }
        if (len >= 2) {
            // GZIP
            if ((m[0] & 0xFF) == 0x1F && (m[1] & 0xFF) == 0x8B) {
                return true;
            }
            // Windows PE MZ
            if (m[0] == 'M' && m[1] == 'Z') {
                return true;
            }
            // Shell shebang
            if (m[0] == '#' && m[1] == '!') {
                return true;
            }
        }
        return false;
    }

    private static String extensionOfEntry(String lowerName) {
        int slash = lowerName.lastIndexOf('/');
        int dot = lowerName.lastIndexOf('.');
        if (dot <= slash || dot == lowerName.length() - 1) {
            return "";
        }
        return lowerName.substring(dot + 1);
    }

    private static ApiException invalidArchive(String detail) {
        return new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "invalid-archive-structure",
                "Invalid Document Archive",
                detail,
                "INVALID_ARCHIVE_STRUCTURE");
    }

    private static final class CountingInputStream extends FilterInputStream {
        private long count;

        CountingInputStream(InputStream in) {
            super(in);
        }

        long bytesRead() {
            return count;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b != -1) {
                count++;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                count += n;
            }
            return n;
        }
    }
}


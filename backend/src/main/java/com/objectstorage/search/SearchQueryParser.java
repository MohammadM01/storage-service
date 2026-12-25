package com.objectstorage.search;

import com.objectstorage.common.exception.ApiException;
import com.objectstorage.search.SearchModels.FileTypeCategory;
import com.objectstorage.search.SearchModels.ScopeFilter;
import com.objectstorage.search.SearchModels.SearchFilters;
import org.springframework.http.HttpStatus;

import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic, bounded Phase 18 search query & filter parser.
 * Rejects unsupported syntax tokens explicitly rather than silently discarding them.
 * Never compiles user-supplied regular expressions and never logs raw queries.
 */
public final class SearchQueryParser {

    public static final int MAX_QUERY_LENGTH = 256;
    public static final int MAX_TOKENS = 16;
    public static final int MAX_TERM_LENGTH = 80;
    public static final long MAX_SEARCH_SIZE_BYTES = 100L * 1024L * 1024L * 1024L; // 100 GiB sanity cap

    private static final Pattern SIZE_PATTERN =
            Pattern.compile("^(>=|<=|>|<|=)?(\\d+(?:\\.\\d+)?)(b|kb|mb|gb|kib|mib|gib)?$");

    private static final Set<String> SUPPORTED_KEYS = Set.of("type", "is", "size", "before", "after");

    private SearchQueryParser() {
    }

    public record ParsedQuery(
            List<String> terms,
            List<String> phrases,
            FileTypeCategory fileType,
            ScopeFilter scope,
            boolean starredOnly,
            boolean recentOnly,
            Long minSizeBytes,
            Long maxSizeBytes,
            Instant modifiedFromInclusive,
            Instant modifiedToExclusive,
            String modifiedFromDate,
            String modifiedToDate
    ) {
        public boolean hasTextQuery() {
            return !terms.isEmpty() || !phrases.isEmpty();
        }

        public String primaryText() {
            if (!phrases.isEmpty()) {
                return phrases.get(0);
            }
            if (!terms.isEmpty()) {
                return String.join(" ", terms);
            }
            return "";
        }
    }

    public static ParsedQuery parse(String rawQuery, SearchFilters explicitFilters) {
        String normalizedRaw = rawQuery == null
                ? ""
                : Normalizer.normalize(rawQuery, Normalizer.Form.NFC).trim();
        if (normalizedRaw.length() > MAX_QUERY_LENGTH) {
            throw invalidSyntax("Search query must not exceed " + MAX_QUERY_LENGTH + " characters.");
        }

        SearchFilters base = explicitFilters != null ? explicitFilters : SearchFilters.empty();
        ZoneId zone = parseZoneId(base.timezone());

        FileTypeCategory fileType = base.fileType() != null ? base.fileType() : FileTypeCategory.ALL;
        ScopeFilter scope = base.scope() != null ? base.scope() : ScopeFilter.ALL;
        boolean starredOnly = Boolean.TRUE.equals(base.starredOnly());
        boolean recentOnly = Boolean.TRUE.equals(base.recentOnly());
        Long minSize = base.minSizeBytes();
        Long maxSize = base.maxSizeBytes();
        LocalDate fromDate = base.modifiedFrom();
        LocalDate toDate = base.modifiedTo();

        if (minSize != null && (minSize < 0 || minSize > MAX_SEARCH_SIZE_BYTES)) {
            throw invalidSyntax("Minimum size filter must be between 0 and 100 GiB.");
        }
        if (maxSize != null && (maxSize < 0 || maxSize > MAX_SEARCH_SIZE_BYTES)) {
            throw invalidSyntax("Maximum size filter must be between 0 and 100 GiB.");
        }

        List<String> terms = new ArrayList<>();
        List<String> phrases = new ArrayList<>();
        List<Token> tokens = tokenize(normalizedRaw);
        if (tokens.size() > MAX_TOKENS) {
            throw invalidSyntax("Search query contains too many terms (maximum " + MAX_TOKENS + ").");
        }

        for (Token token : tokens) {
            String value = token.text();
            if (value.isEmpty()) {
                continue;
            }
            if (value.length() > MAX_TERM_LENGTH) {
                throw invalidSyntax("Each search term must not exceed " + MAX_TERM_LENGTH + " characters.");
            }
            if (token.quoted()) {
                String cleanPhrase = value.toLowerCase(Locale.ROOT).trim();
                if (!cleanPhrase.isEmpty()) {
                    phrases.add(cleanPhrase);
                }
                continue;
            }

            int colonIdx = value.indexOf(':');
            if (colonIdx > 0 && colonIdx < value.length() - 1) {
                String key = value.substring(0, colonIdx).toLowerCase(Locale.ROOT);
                String filterVal = value.substring(colonIdx + 1).trim();
                if (!SUPPORTED_KEYS.contains(key)) {
                    throw invalidSyntax("Unsupported search filter '" + key
                            + ":'. Supported filters: type, is, size, before, after.");
                }
                switch (key) {
                    case "type" -> {
                        FileTypeCategory parsed = parseTypeToken(filterVal);
                        if (parsed == FileTypeCategory.FOLDERS) {
                            scope = ScopeFilter.FOLDERS;
                            fileType = FileTypeCategory.FOLDERS;
                        } else {
                            fileType = parsed;
                        }
                    }
                    case "is" -> {
                        String low = filterVal.toLowerCase(Locale.ROOT);
                        if ("starred".equals(low)) {
                            starredOnly = true;
                        } else if ("recent".equals(low)) {
                            recentOnly = true;
                        } else if ("folder".equals(low) || "folders".equals(low)) {
                            scope = ScopeFilter.FOLDERS;
                        } else if ("file".equals(low) || "files".equals(low)) {
                            scope = ScopeFilter.FILES;
                        } else {
                            throw invalidSyntax("Unsupported 'is:' filter value '" + filterVal
                                    + "'. Use is:starred, is:recent, is:file, or is:folder.");
                        }
                    }
                    case "size" -> {
                        SizeBound bound = parseSizeToken(filterVal);
                        if (bound.min() != null) {
                            minSize = minSize == null ? bound.min() : Math.max(minSize, bound.min());
                        }
                        if (bound.max() != null) {
                            maxSize = maxSize == null ? bound.max() : Math.min(maxSize, bound.max());
                        }
                    }
                    case "before" -> {
                        LocalDate parsed = parseDateToken(filterVal, "before");
                        toDate = toDate == null ? parsed : (parsed.isBefore(toDate) ? parsed : toDate);
                    }
                    case "after" -> {
                        LocalDate parsed = parseDateToken(filterVal, "after");
                        fromDate = fromDate == null ? parsed : (parsed.isAfter(fromDate) ? parsed : fromDate);
                    }
                    default -> throw invalidSyntax("Unsupported search filter '" + key + ":'.");
                }
                continue;
            }
            if (value.endsWith(":") && SUPPORTED_KEYS.contains(value.substring(0, value.length() - 1).toLowerCase(Locale.ROOT))) {
                throw invalidSyntax("Missing value for filter '" + value + "'.");
            }

            terms.add(value.toLowerCase(Locale.ROOT));
        }

        if (minSize != null && maxSize != null && minSize > maxSize) {
            throw invalidSyntax("Minimum file size cannot exceed maximum file size.");
        }
        if (fromDate != null && toDate != null && fromDate.isAfter(toDate)) {
            throw invalidSyntax("Start date ('after') cannot be after end date ('before').");
        }

        // Deduplicate while preserving order.
        List<String> uniqueTerms = new ArrayList<>(new LinkedHashSet<>(terms));
        List<String> uniquePhrases = new ArrayList<>(new LinkedHashSet<>(phrases));

        Instant modifiedFrom = fromDate != null ? fromDate.atStartOfDay(zone).toInstant() : null;
        Instant modifiedTo = toDate != null ? toDate.plusDays(1).atStartOfDay(zone).toInstant() : null;

        return new ParsedQuery(
                uniqueTerms,
                uniquePhrases,
                fileType,
                scope,
                starredOnly,
                recentOnly,
                minSize,
                maxSize,
                modifiedFrom,
                modifiedTo,
                fromDate != null ? fromDate.toString() : null,
                toDate != null ? toDate.toString() : null);
    }

    /**
     * Escapes LIKE/ILIKE wildcard characters using backslash as the escape character.
     */
    public static String escapeLikePattern(String input) {
        StringBuilder sb = new StringBuilder(input.length() + 8);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    public static String categorizeMime(String contentType, String displayName) {
        String mime = contentType == null ? "" : contentType.split(";")[0].trim().toLowerCase(Locale.ROOT);
        if ("application/pdf".equals(mime)) return "PDF";
        if (mime.startsWith("image/")) return "IMAGES";
        if (mime.startsWith("video/")) return "VIDEOS";
        if ("text/plain".equals(mime) || "text/csv".equals(mime)) return "TEXT";
        if (mime.contains("spreadsheetml") || mime.equals("application/vnd.ms-excel")) return "SPREADSHEETS";
        if (mime.contains("presentationml") || mime.equals("application/vnd.ms-powerpoint")) return "PRESENTATIONS";
        if (mime.contains("wordprocessingml") || mime.equals("application/msword")) return "DOCUMENTS";
        String ext = extractExtension(displayName);
        return switch (ext) {
            case "pdf" -> "PDF";
            case "png", "jpg", "jpeg", "webp" -> "IMAGES";
            case "mp4" -> "VIDEOS";
            case "txt", "csv" -> "TEXT";
            case "xlsx", "xls" -> "SPREADSHEETS";
            case "pptx", "ppt" -> "PRESENTATIONS";
            case "docx", "doc" -> "DOCUMENTS";
            default -> "OTHER";
        };
    }

    public static String extractExtension(String displayName) {
        if (displayName == null) return "";
        int dot = displayName.lastIndexOf('.');
        if (dot <= 0 || dot == displayName.length() - 1) return "";
        return displayName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private record Token(String text, boolean quoted) {
    }

    private record SizeBound(Long min, Long max) {
    }

    private static List<Token> tokenize(String raw) {
        List<Token> out = new ArrayList<>();
        int i = 0;
        int n = raw.length();
        while (i < n) {
            while (i < n && Character.isWhitespace(raw.charAt(i))) i++;
            if (i >= n) break;
            if (raw.charAt(i) == '"') {
                int end = raw.indexOf('"', i + 1);
                if (end < 0) {
                    throw invalidSyntax("Unclosed quote in search query.");
                }
                String phrase = raw.substring(i + 1, end);
                if (!phrase.isBlank()) {
                    out.add(new Token(phrase, true));
                }
                i = end + 1;
            } else {
                int start = i;
                while (i < n && !Character.isWhitespace(raw.charAt(i))) {
                    if (raw.charAt(i) == '"') {
                        throw invalidSyntax("Quotes must surround complete search phrases.");
                    }
                    i++;
                }
                out.add(new Token(raw.substring(start, i), false));
            }
        }
        return out;
    }

    private static ZoneId parseZoneId(String tz) {
        if (tz == null || tz.isBlank()) return ZoneOffset.UTC;
        try {
            return ZoneId.of(tz.trim());
        } catch (Exception ex) {
            return ZoneOffset.UTC;
        }
    }

    private static FileTypeCategory parseTypeToken(String raw) {
        String t = raw.toLowerCase(Locale.ROOT);
        return switch (t) {
            case "all" -> FileTypeCategory.ALL;
            case "folder", "folders" -> FileTypeCategory.FOLDERS;
            case "doc", "docs", "document", "documents", "docx" -> FileTypeCategory.DOCUMENTS;
            case "pdf" -> FileTypeCategory.PDF;
            case "image", "images", "img", "png", "jpg", "jpeg", "webp" -> FileTypeCategory.IMAGES;
            case "video", "videos", "mp4" -> FileTypeCategory.VIDEOS;
            case "sheet", "sheets", "spreadsheet", "spreadsheets", "xlsx" -> FileTypeCategory.SPREADSHEETS;
            case "slide", "slides", "presentation", "presentations", "pptx" -> FileTypeCategory.PRESENTATIONS;
            case "text", "txt", "csv" -> FileTypeCategory.TEXT;
            case "other" -> FileTypeCategory.OTHER;
            default -> throw invalidSyntax("Unsupported type filter '" + raw
                    + "'. Supported: folder, pdf, document, image, video, spreadsheet, presentation, text, other.");
        };
    }

    private static SizeBound parseSizeToken(String raw) {
        Matcher m = SIZE_PATTERN.matcher(raw.toLowerCase(Locale.ROOT));
        if (!m.matches()) {
            throw invalidSyntax("Invalid size filter '" + raw + "'. Examples: size:>10MB, size:<1MB, size:>=500KB.");
        }
        String op = m.group(1) != null ? m.group(1) : "=";
        double number;
        try {
            number = Double.parseDouble(m.group(2));
        } catch (NumberFormatException ex) {
            throw invalidSyntax("Invalid numeric size '" + raw + "'.");
        }
        String unit = m.group(3) != null ? m.group(3) : "b";
        long mult = switch (unit) {
            case "kb" -> 1_000L;
            case "mb" -> 1_000_000L;
            case "gb" -> 1_000_000_000L;
            case "kib" -> 1_024L;
            case "mib" -> 1_024L * 1_024L;
            case "gib" -> 1_024L * 1_024L * 1_024L;
            default -> 1L;
        };
        double scaled = number * mult;
        if (!Double.isFinite(scaled) || scaled < 0 || scaled > MAX_SEARCH_SIZE_BYTES) {
            throw invalidSyntax("Size filter must be between 0 and 100 GiB.");
        }
        long bytes = Math.round(scaled);
        return switch (op) {
            case ">" -> new SizeBound(bytes + 1L, null);
            case ">=" -> new SizeBound(bytes, null);
            case "<" -> new SizeBound(null, Math.max(0L, bytes - 1L));
            case "<=" -> new SizeBound(null, bytes);
            default -> new SizeBound(bytes, bytes);
        };
    }

    private static LocalDate parseDateToken(String raw, String key) {
        try {
            return LocalDate.parse(raw);
        } catch (DateTimeParseException ex) {
            throw invalidSyntax("Invalid date for '" + key + ":' (" + raw + "). Use ISO format YYYY-MM-DD.");
        }
    }

    static ApiException invalidSyntax(String message) {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "invalid-search-syntax",
                "Invalid Search Query",
                message,
                "INVALID_SEARCH_SYNTAX");
    }
}

package com.objectstorage.identity;

import org.springframework.stereotype.Component;
import ua_parser.Client;
import ua_parser.Parser;

import java.util.Locale;

/**
 * Parses untrusted User-Agent headers locally using {@code com.github.ua-parser:uap-java}.
 * Sanitizes control characters and caps length BEFORE parsing to bound CPU and memory.
 * Never treats parsed browser metadata as proof of device identity.
 */
@Component
class DeviceInfoParser {

    static final int MAX_USER_AGENT_LENGTH = 512;
    static final int MAX_SUMMARY_LENGTH = 255;
    static final int MAX_NAME_LENGTH = 64;
    static final int MAX_VERSION_LENGTH = 32;

    private volatile Parser parser;

    private Parser getParser() {
        Parser p = this.parser;
        if (p == null) {
            synchronized (this) {
                p = this.parser;
                if (p == null) {
                    p = new Parser();
                    this.parser = p;
                }
            }
        }
        return p;
    }

    record DeviceInfo(
            String browserName,
            String browserVersion,
            String osName,
            String osVersion,
            String deviceCategory,
            String userAgentSummary
    ) {
        String displayLabel() {
            String browser = browserVersion.isEmpty() ? browserName : browserName + " " + browserVersion;
            String os = osVersion.isEmpty() ? osName : osName + " " + osVersion;
            return browser + " on " + os;
        }
    }

    DeviceInfo parse(String rawUserAgent) {
        String sanitized = sanitize(rawUserAgent, MAX_USER_AGENT_LENGTH);
        if (sanitized.isEmpty()) {
            return new DeviceInfo("Unknown", "", "Unknown", "", "UNKNOWN", "");
        }

        try {
            Client client = getParser().parse(sanitized);
            String browserName = normalizeLabel(client.userAgent != null ? client.userAgent.family : null, "Unknown", MAX_NAME_LENGTH);
            String browserVersion = joinVersion(
                    client.userAgent != null ? client.userAgent.major : null,
                    client.userAgent != null ? client.userAgent.minor : null);
            String osName = normalizeLabel(client.os != null ? client.os.family : null, "Unknown", MAX_NAME_LENGTH);
            String osVersion = joinVersion(
                    client.os != null ? client.os.major : null,
                    client.os != null ? client.os.minor : null);
            String category = classifyDevice(
                    sanitized,
                    client.device != null ? client.device.family : null,
                    osName);
            String summary = truncate(sanitized, MAX_SUMMARY_LENGTH);
            return new DeviceInfo(browserName, browserVersion, osName, osVersion, category, summary);
        } catch (RuntimeException ex) {
            return new DeviceInfo("Unknown", "", "Unknown", "", "UNKNOWN", truncate(sanitized, MAX_SUMMARY_LENGTH));
        }
    }

    private static String classifyDevice(String ua, String deviceFamily, String osName) {
        String lowerUa = ua.toLowerCase(Locale.ROOT);
        String lowerFamily = deviceFamily != null ? deviceFamily.toLowerCase(Locale.ROOT) : "";
        String lowerOs = osName.toLowerCase(Locale.ROOT);

        if (lowerUa.contains("ipad") || lowerUa.contains("tablet") || lowerFamily.contains("ipad")
                || lowerFamily.contains("tablet") || lowerFamily.contains("kindle")
                || (lowerUa.contains("android") && !lowerUa.contains("mobile"))) {
            return "TABLET";
        }
        if (lowerUa.contains("mobi") || lowerUa.contains("iphone") || lowerUa.contains("ipod")
                || lowerFamily.contains("iphone") || lowerOs.equals("ios") || lowerOs.equals("android")) {
            return "MOBILE";
        }
        if (lowerOs.contains("windows") || lowerOs.contains("mac os") || lowerOs.contains("linux")
                || lowerOs.contains("chrome os") || lowerOs.contains("ubuntu") || lowerOs.contains("fedora")
                || lowerFamily.equals("mac") || lowerFamily.equals("other")) {
            if (!lowerUa.contains("curl") && !lowerUa.contains("wget") && !lowerUa.contains("bot")) {
                return "DESKTOP";
            }
        }
        return "UNKNOWN";
    }

    private static String joinVersion(String major, String minor) {
        String maj = sanitizeToken(major);
        if (maj.isEmpty()) {
            return "";
        }
        String min = sanitizeToken(minor);
        String joined = min.isEmpty() ? maj : maj + "." + min;
        return truncate(joined, MAX_VERSION_LENGTH);
    }

    private static String normalizeLabel(String value, String fallback, int maxLen) {
        if (value == null) {
            return fallback;
        }
        String clean = sanitize(value, maxLen);
        if (clean.isEmpty() || "Other".equalsIgnoreCase(clean)) {
            return fallback;
        }
        return clean;
    }

    private static String sanitizeToken(String value) {
        if (value == null) {
            return "";
        }
        String clean = value.replaceAll("[^A-Za-z0-9._-]", "");
        return truncate(clean, MAX_VERSION_LENGTH);
    }

    static String sanitize(String input, int maxLen) {
        if (input == null) {
            return "";
        }
        int end = Math.min(input.length(), maxLen);
        StringBuilder sb = new StringBuilder(end);
        for (int i = 0; i < end; i++) {
            char c = input.charAt(i);
            // Strip control characters, CR/LF, DEL, and angle brackets to stay log- and display-safe.
            if (c < 0x20 || c == 0x7F || c == '<' || c == '>') {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        return sb.toString().replaceAll("\\s+", " ").trim();
    }

    private static String truncate(String s, int maxLen) {
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}

package com.objectstorage.identity;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Resolves and masks client IP addresses safely:
 * - Trusts {@code X-Forwarded-For} strictly when the immediate socket peer matches
 *   configured {@code app.sessions.trusted-proxies} (exact IP or CIDR).
 * - Masks IPv4 addresses to {@code /24} and IPv6 addresses to {@code /48} to minimize stored PII.
 */
@Component
public class IpAddressMasker {

    private final List<CidrBlock> trustedProxyBlocks;
    private final boolean vercelProxyEnabled;

    IpAddressMasker(SessionProperties properties) {
        Objects.requireNonNull(properties, "properties must not be null");
        this.trustedProxyBlocks = parseTrustedProxies(properties.getTrustedProxies());
        this.vercelProxyEnabled = properties.isVercelProxyEnabled();
    }

    String resolveAndMask(HttpServletRequest request) {
        if (request == null) {
            return "unknown";
        }
        return mask(resolveEffectiveIp(request));
    }

    public String resolveEffectiveIp(HttpServletRequest request) {
        if (vercelProxyEnabled) {
            // Vercel Edge overwrites x-vercel-forwarded-for and x-real-ip on ingress.
            // Only enable app.sessions.vercel-proxy-enabled=true behind Vercel — never on unproxied hosts.
            String vercelIp = extractRightmostValidIp(request.getHeader("x-vercel-forwarded-for"));
            if (vercelIp != null) {
                return vercelIp;
            }
            String realIp = extractRightmostValidIp(request.getHeader("x-real-ip"));
            if (realIp != null) {
                return realIp;
            }
        }
        String remoteAddr = safeTrim(request.getRemoteAddr());
        if (remoteAddr.isEmpty()) {
            return "unknown";
        }
        if (isTrustedProxy(remoteAddr)) {
            String xff = safeTrim(request.getHeader("X-Forwarded-For"));
            if (!xff.isEmpty()) {
                // Walk right-to-left skipping trusted proxies; take first untrusted hop.
                String[] parts = xff.split(",");
                for (int i = parts.length - 1; i >= 0; i--) {
                    String candidate = safeTrim(parts[i]);
                    if (isValidIpLiteral(candidate) && !isTrustedProxy(candidate)) {
                        return candidate;
                    }
                }
            }
        }
        return remoteAddr;
    }

    private static String extractRightmostValidIp(String headerValue) {
        String raw = safeTrim(headerValue);
        if (raw.isEmpty()) {
            return null;
        }
        String[] parts = raw.split(",");
        for (int i = parts.length - 1; i >= 0; i--) {
            String candidate = safeTrim(parts[i]);
            if (isValidIpLiteral(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    boolean isTrustedProxy(String ip) {
        if (trustedProxyBlocks.isEmpty()) {
            return false;
        }
        InetAddress addr = tryParseIp(ip);
        if (addr == null) {
            return false;
        }
        for (CidrBlock block : trustedProxyBlocks) {
            if (block.contains(addr)) {
                return true;
            }
        }
        return false;
    }

    static String mask(String rawIp) {
        String ip = safeTrim(rawIp);
        if (ip.isEmpty() || "unknown".equalsIgnoreCase(ip)) {
            return "unknown";
        }
        InetAddress addr = tryParseIp(ip);
        if (addr == null) {
            return "unknown";
        }
        if (addr instanceof Inet4Address) {
            byte[] b = addr.getAddress();
            return (b[0] & 0xFF) + "." + (b[1] & 0xFF) + "." + (b[2] & 0xFF) + ".0/24";
        }
        if (addr instanceof Inet6Address) {
            if (addr.isLoopbackAddress()) {
                return "::1";
            }
            byte[] b = addr.getAddress();
            return String.format("%02x%02x:%02x%02x:%02x%02x::/48",
                    b[0] & 0xFF, b[1] & 0xFF, b[2] & 0xFF, b[3] & 0xFF, b[4] & 0xFF, b[5] & 0xFF);
        }
        return "unknown";
    }

    private static List<CidrBlock> parseTrustedProxies(String config) {
        if (config == null || config.isBlank()) {
            return List.of();
        }
        List<CidrBlock> blocks = new ArrayList<>();
        for (String entry : config.split(",")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) continue;
            int slash = trimmed.indexOf('/');
            String ipPart = slash >= 0 ? trimmed.substring(0, slash).trim() : trimmed;
            InetAddress addr = tryParseIp(ipPart);
            if (addr == null) continue;
            int maxBits = addr.getAddress().length * 8;
            int prefixLen = maxBits;
            if (slash >= 0) {
                try {
                    prefixLen = Integer.parseInt(trimmed.substring(slash + 1).trim());
                } catch (NumberFormatException ex) {
                    continue;
                }
                if (prefixLen < 0 || prefixLen > maxBits) continue;
            }
            blocks.add(new CidrBlock(addr.getAddress(), prefixLen));
        }
        return List.copyOf(blocks);
    }

    private static boolean isValidIpLiteral(String candidate) {
        return tryParseIp(candidate) != null;
    }

    private static InetAddress tryParseIp(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 64) {
            return null;
        }
        // Only allow IP literals (never trigger DNS lookups!).
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F') || c == '.' || c == ':';
            if (!ok) {
                return null;
            }
        }
        try {
            return InetAddress.getByName(raw);
        } catch (UnknownHostException ex) {
            return null;
        }
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    private record CidrBlock(byte[] networkBytes, int prefixBits) {
        boolean contains(InetAddress candidate) {
            byte[] cand = candidate.getAddress();
            if (cand.length != networkBytes.length) {
                return false;
            }
            int fullBytes = prefixBits / 8;
            int remBits = prefixBits % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (cand[i] != networkBytes[i]) {
                    return false;
                }
            }
            if (remBits > 0) {
                int mask = 0xFF << (8 - remBits);
                return (cand[fullBytes] & mask) == (networkBytes[fullBytes] & mask);
            }
            return true;
        }
    }
}

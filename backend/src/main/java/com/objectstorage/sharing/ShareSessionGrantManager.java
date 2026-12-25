package com.objectstorage.sharing;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Manages short-lived server-validated public share access grants and single-use proxy stream
 * nonces inside {@link HttpSession} (backed by Spring Session JDBC).
 *
 * Serialization invariant: stores strictly {@code HashMap<String, String>} entries so JDBC session
 * serialization never depends on custom class descriptors or leaks sensitive data into cookies.
 */
@Component
public class ShareSessionGrantManager {

    static final String ATTR_GRANTS = "obstrix.share.grants";
    static final String ATTR_STREAM_NONCES = "obstrix.share.streamNonces";
    static final int MAX_GRANTS_PER_SESSION = 32;
    static final int MAX_STREAM_NONCES_PER_SESSION = 16;
    static final Duration STREAM_NONCE_TTL = Duration.ofSeconds(60);

    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();

    ShareSessionGrantManager(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    public record ValidGrant(Instant expiresAt) {
    }

    @SuppressWarnings("unchecked")
    public ValidGrant getValidGrant(HttpServletRequest request, UUID shareLinkId, long expectedPolicyRevision) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object raw = session.getAttribute(ATTR_GRANTS);
        if (!(raw instanceof Map<?, ?> mapObj)) {
            return null;
        }
        Map<String, String> map = (Map<String, String>) mapObj;
        String encoded = map.get(shareLinkId.toString());
        if (encoded == null) {
            return null;
        }
        int sep = encoded.indexOf(':');
        if (sep <= 0) {
            map.remove(shareLinkId.toString());
            return null;
        }
        try {
            long rev = Long.parseLong(encoded.substring(0, sep));
            long expEpochMs = Long.parseLong(encoded.substring(sep + 1));
            Instant expiresAt = Instant.ofEpochMilli(expEpochMs);
            if (rev != expectedPolicyRevision || !clock.instant().isBefore(expiresAt)) {
                map.remove(shareLinkId.toString());
                session.setAttribute(ATTR_GRANTS, map);
                return null;
            }
            return new ValidGrant(expiresAt);
        } catch (NumberFormatException ex) {
            map.remove(shareLinkId.toString());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public Instant storeGrant(HttpServletRequest request,
                              UUID shareLinkId,
                              long policyRevision,
                              Instant shareExpiresAt) {
        HttpSession session = request.getSession(true);
        Instant now = clock.instant();
        Instant cap = now.plus(ShareService.ACCESS_GRANT_TTL);
        Instant expiresAt = shareExpiresAt.isBefore(cap) ? shareExpiresAt : cap;

        Map<String, String> map;
        Object raw = session.getAttribute(ATTR_GRANTS);
        if (raw instanceof Map<?, ?> existing) {
            map = new HashMap<>((Map<String, String>) existing);
        } else {
            map = new HashMap<>();
        }
        pruneExpired(map, now.toEpochMilli(), MAX_GRANTS_PER_SESSION - 1);
        map.put(shareLinkId.toString(), policyRevision + ":" + expiresAt.toEpochMilli());
        session.setAttribute(ATTR_GRANTS, map);
        return expiresAt;
    }

    @SuppressWarnings("unchecked")
    public String issueStreamNonce(HttpServletRequest request,
                                   UUID shareLinkId,
                                   long policyRevision,
                                   Instant shareExpiresAt) {
        HttpSession session = request.getSession(true);
        Instant now = clock.instant();
        Instant cap = now.plus(STREAM_NONCE_TTL);
        Instant expiresAt = shareExpiresAt.isBefore(cap) ? shareExpiresAt : cap;

        byte[] bytes = new byte[18];
        secureRandom.nextBytes(bytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);

        Map<String, String> map;
        Object raw = session.getAttribute(ATTR_STREAM_NONCES);
        if (raw instanceof Map<?, ?> existing) {
            map = new HashMap<>((Map<String, String>) existing);
        } else {
            map = new HashMap<>();
        }
        pruneExpired(map, now.toEpochMilli(), MAX_STREAM_NONCES_PER_SESSION - 1);
        map.put(nonce, shareLinkId + ":" + policyRevision + ":" + expiresAt.toEpochMilli());
        session.setAttribute(ATTR_STREAM_NONCES, map);
        return nonce;
    }

    @SuppressWarnings("unchecked")
    public boolean consumeStreamNonce(HttpServletRequest request,
                                      String nonce,
                                      UUID expectedShareLinkId,
                                      long expectedPolicyRevision) {
        if (nonce == null || nonce.isBlank() || nonce.length() > 64) {
            return false;
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return false;
        }
        Object raw = session.getAttribute(ATTR_STREAM_NONCES);
        if (!(raw instanceof Map<?, ?> existing)) {
            return false;
        }
        Map<String, String> map = new HashMap<>((Map<String, String>) existing);
        String value = map.remove(nonce.trim());
        session.setAttribute(ATTR_STREAM_NONCES, map);
        if (value == null) {
            return false;
        }
        String[] parts = value.split(":");
        if (parts.length != 3) {
            return false;
        }
        try {
            UUID shareId = UUID.fromString(parts[0]);
            long rev = Long.parseLong(parts[1]);
            Instant exp = Instant.ofEpochMilli(Long.parseLong(parts[2]));
            return shareId.equals(expectedShareLinkId)
                    && rev == expectedPolicyRevision
                    && clock.instant().isBefore(exp);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static void pruneExpired(Map<String, String> map, long nowMs, int maxKeep) {
        Iterator<Map.Entry<String, String>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            String val = it.next().getValue();
            int lastColon = val.lastIndexOf(':');
            if (lastColon < 0) {
                it.remove();
                continue;
            }
            try {
                if (Long.parseLong(val.substring(lastColon + 1)) <= nowMs) {
                    it.remove();
                }
            } catch (NumberFormatException ex) {
                it.remove();
            }
        }
        Iterator<String> keyIt = map.keySet().iterator();
        while (map.size() > maxKeep && keyIt.hasNext()) {
            keyIt.next();
            keyIt.remove();
        }
    }
}

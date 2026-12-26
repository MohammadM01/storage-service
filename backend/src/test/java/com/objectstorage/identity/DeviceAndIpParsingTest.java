package com.objectstorage.identity;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeviceAndIpParsingTest {

    @Test
    void parsesDesktopMobileTabletAndUnknownUserAgentsSafely() {
        DeviceInfoParser parser = new DeviceInfoParser();

        var desktop = parser.parse("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.86 Safari/537.36");
        assertEquals("DESKTOP", desktop.deviceCategory());
        assertTrue(desktop.browserName().toLowerCase().contains("chrome"));
        assertTrue(desktop.osName().toLowerCase().contains("windows"));

        var mobile = parser.parse("Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Mobile/15E148 Safari/604.1");
        assertEquals("MOBILE", mobile.deviceCategory());
        assertTrue(mobile.osName().toLowerCase().contains("ios"));

        var tablet = parser.parse("Mozilla/5.0 (iPad; CPU OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1");
        assertEquals("TABLET", tablet.deviceCategory());

        var blank = parser.parse(null);
        assertEquals("UNKNOWN", blank.deviceCategory());
        assertEquals("Unknown", blank.browserName());
    }

    @Test
    void sanitizesOversizedAndMaliciousUserAgentStrings() {
        DeviceInfoParser parser = new DeviceInfoParser();
        String evil = "<script>alert(1)</script>\r\n\u0000" + "A".repeat(2000);
        var info = parser.parse(evil);
        assertTrue(info.userAgentSummary().length() <= DeviceInfoParser.MAX_SUMMARY_LENGTH);
        assertFalse(info.userAgentSummary().contains("<"));
        assertFalse(info.userAgentSummary().contains(">"));
        assertFalse(info.userAgentSummary().contains("\n"));
        assertFalse(info.userAgentSummary().contains("\r"));
        assertFalse(info.userAgentSummary().contains("\u0000"));
    }

    @Test
    void ignoresSpoofedForwardedHeadersFromUntrustedPeersAndTrustsConfiguredCidr() {
        SessionProperties untrustedProps = new SessionProperties();
        IpAddressMasker strictMasker = new IpAddressMasker(untrustedProps);

        MockHttpServletRequest spoofed = new MockHttpServletRequest();
        spoofed.setRemoteAddr("198.51.100.42");
        spoofed.addHeader("X-Forwarded-For", "1.2.3.4");
        assertEquals("198.51.100.0/24", strictMasker.resolveAndMask(spoofed));

        SessionProperties trustedProps = new SessionProperties();
        trustedProps.setTrustedProxies("10.0.0.0/8, 172.16.0.1");
        IpAddressMasker proxyMasker = new IpAddressMasker(trustedProps);

        MockHttpServletRequest proxied = new MockHttpServletRequest();
        proxied.setRemoteAddr("10.1.2.3");
        proxied.addHeader("X-Forwarded-For", "203.0.113.99, 172.16.0.1");
        assertEquals("203.0.113.0/24", proxyMasker.resolveAndMask(proxied));

        // Walk right-to-left stops at first untrusted hop (prevents client prepending fake IP).
        MockHttpServletRequest doubleHeader = new MockHttpServletRequest();
        doubleHeader.setRemoteAddr("10.1.2.3");
        doubleHeader.addHeader("X-Forwarded-For", "8.8.8.8, 203.0.113.55");
        assertEquals("203.0.113.0/24", proxyMasker.resolveAndMask(doubleHeader));

        assertEquals("2001:0db8:abcd::/48", IpAddressMasker.mask("2001:db8:abcd:1234::99"));
        assertEquals("::1", IpAddressMasker.mask("::1"));
    }

    @Test
    void vercelProxyModeReadsPlatformHeadersSafelyAndDefaultModeIgnoresThem() {
        // Default mode MUST ignore x-vercel-forwarded-for and x-real-ip completely.
        SessionProperties defaultProps = new SessionProperties();
        IpAddressMasker defaultMasker = new IpAddressMasker(defaultProps);
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("198.51.100.10");
        req.addHeader("x-vercel-forwarded-for", "203.0.113.77");
        req.addHeader("x-real-ip", "203.0.113.88");
        assertEquals("198.51.100.0/24", defaultMasker.resolveAndMask(req));

        // Explicit Vercel proxy mode resolves rightmost valid IP literal from x-vercel-forwarded-for.
        SessionProperties vercelProps = new SessionProperties();
        vercelProps.setVercelProxyEnabled(true);
        IpAddressMasker vercelMasker = new IpAddressMasker(vercelProps);
        assertEquals("203.0.113.0/24", vercelMasker.resolveAndMask(req));

        // Comma-separated x-vercel-forwarded-for picks rightmost valid IP literal.
        MockHttpServletRequest multi = new MockHttpServletRequest();
        multi.setRemoteAddr("10.0.0.1");
        multi.addHeader("x-vercel-forwarded-for", "8.8.8.8, 203.0.113.44");
        assertEquals("203.0.113.0/24", vercelMasker.resolveAndMask(multi));

        // Falls back to x-real-ip when x-vercel-forwarded-for is absent or malformed (never DNS).
        MockHttpServletRequest fallback = new MockHttpServletRequest();
        fallback.setRemoteAddr("10.0.0.1");
        fallback.addHeader("x-vercel-forwarded-for", "not-an-ip.example.com");
        fallback.addHeader("x-real-ip", "2001:db8:abcd:9999::1");
        assertEquals("2001:0db8:abcd::/48", vercelMasker.resolveAndMask(fallback));
    }
}

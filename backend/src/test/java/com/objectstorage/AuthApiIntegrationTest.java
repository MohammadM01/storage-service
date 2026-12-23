package com.objectstorage;

import com.objectstorage.common.web.CorrelationIdFilter;
import com.objectstorage.identity.InMemoryRateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real end-to-end HTTP integration tests for CSRF, registration, login, session rotation,
 * Spring Session JDBC persistence, /me, account disabling, rate limiting, and logout.
 *
 * Uses local HTTP cookie override (secure=false) solely so java.net.http.HttpClient transmits
 * cookies over http://localhost; production secure=true default is verified in SecurityFoundationIntegrationTest.
 * Never prints passwords, hashes, cookies, or session IDs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@TestPropertySource(properties = "server.servlet.session.cookie.secure=false")
class AuthApiIntegrationTest {

    private static final String VALID_PASSWORD = "Strong-Session-Test-Password-77!";

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private InMemoryRateLimiter rateLimiter;

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void clearRateLimits() {
        rateLimiter.clearAll();
    }

    @Test
    void shouldExecuteFullThirteenStepRegisterLoginRotateCsrfMeLogoutReLoginFlow() throws Exception {
        CookieManager jar = new CookieManager();
        jar.setCookiePolicy(CookiePolicy.ACCEPT_ALL);
        HttpClient client = newCookieClient(jar);
        String email = uniqueEmail("e2e-flow");

        // 1. GET CSRF token
        String anonCsrf = fetchCsrf(client);
        String preLoginSessionCookie = currentSessionCookieValue(jar);
        assertNotNull(preLoginSessionCookie);

        // 2. Register user
        HttpResponse<String> regRes = postJson(client, "/api/v1/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", anonCsrf);
        assertEquals(201, regRes.statusCode());
        UUID userId = UUID.fromString(objectMapper.readTree(regRes.body()).get("userId").asText());

        // 3. Confirm unauthenticated state
        assertProblem(sendGet(client, "/api/v1/auth/me"), 401, "UNAUTHORIZED");

        // 4. Login with valid credentials
        HttpResponse<String> loginRes = postJson(client, "/api/v1/auth/login",
                "{\"email\":\"  " + email.toUpperCase(Locale.ROOT) + " \",\"password\":\"" + VALID_PASSWORD + "\"}",
                anonCsrf);
        assertEquals(200, loginRes.statusCode());
        assertTrue(loginRes.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertFalse(loginRes.body().contains(VALID_PASSWORD));
        assertFalse(loginRes.body().contains("argon2"));
        assertEquals(userId.toString(), objectMapper.readTree(loginRes.body()).get("userId").asText());

        // 5. Verify session ID rotation (never print session IDs)
        String postLoginSessionCookie = currentSessionCookieValue(jar);
        assertNotNull(postLoginSessionCookie);
        assertNotEquals(preLoginSessionCookie, postLoginSessionCookie,
                "Session ID MUST rotate on successful login (session fixation guard)");

        // Verify pre-login CSRF token cannot be reused after login rotation
        assertProblem(postJson(client, "/api/v1/auth/logout", "", anonCsrf), 403, "CSRF_INVALID");

        // 6. Obtain fresh post-login CSRF token
        String authCsrf = fetchCsrf(client);
        assertNotEquals(anonCsrf, authCsrf);

        // 7. GET authenticated user (/me)
        HttpResponse<String> meRes = sendGet(client, "/api/v1/auth/me");
        assertEquals(200, meRes.statusCode());
        assertTrue(meRes.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        JsonNode meJson = objectMapper.readTree(meRes.body());
        assertEquals(userId.toString(), meJson.get("userId").asText());
        assertEquals(email, meJson.get("email").asText());
        assertEquals("ACTIVE", meJson.get("accountStatus").asText());
        assertTrue(meJson.hasNonNull("createdAt"));
        assertFalse(meRes.body().contains("passwordHash"));
        assertFalse(meRes.body().contains("argon2"));
        assertFalse(meRes.body().contains(postLoginSessionCookie));

        // 8. Verify authenticated session exists in PostgreSQL and stores NO password/hash
        assertSessionRowExistsAndContainsNoPassword(email, VALID_PASSWORD);

        // 9. Logout with valid CSRF
        HttpResponse<String> logoutRes = postJson(client, "/api/v1/auth/logout", "", authCsrf);
        assertEquals(204, logoutRes.statusCode());
        String logoutSetCookie = logoutRes.headers().allValues("Set-Cookie").stream()
                .filter(c -> c.startsWith("SESSION="))
                .findFirst()
                .orElse("");
        assertTrue(logoutSetCookie.contains("Max-Age=0"));
        assertTrue(logoutSetCookie.contains("HttpOnly"));

        // 10. Verify previous session cookie is unusable on the server
        HttpClient replayClient = newCookieClient(new CookieManager());
        HttpResponse<String> replayRes = replayClient.send(
                HttpRequest.newBuilder(uri("/api/v1/auth/me"))
                        .header("Cookie", "SESSION=" + postLoginSessionCookie)
                        .GET()
                        .timeout(Duration.ofSeconds(10))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, replayRes.statusCode());

        // 11. Verify /me returns 401
        assertProblem(sendGet(client, "/api/v1/auth/me"), 401, "UNAUTHORIZED");

        // 12. Obtain a fresh anonymous CSRF token
        String reLoginCsrf = fetchCsrf(client);

        // 13. Login again successfully
        HttpResponse<String> loginAgain = postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", reLoginCsrf);
        assertEquals(200, loginAgain.statusCode());
        assertEquals(200, sendGet(client, "/api/v1/auth/me").statusCode());
    }

    @Test
    void shouldRejectInvalidCredentialsUnknownEmailAndNonActiveAccountsUniformly() throws Exception {
        HttpClient client = newCookieClient(new CookieManager());
        String csrf = fetchCsrf(client);
        String email = uniqueEmail("acct-states");
        registerUser(client, csrf, email, VALID_PASSWORD);

        // Unknown email and wrong password return identical generic 401 INVALID_CREDENTIALS
        assertProblem(postJson(client, "/api/v1/auth/login",
                        "{\"email\":\"" + uniqueEmail("nobody") + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrf),
                401, "INVALID_CREDENTIALS");
        assertProblem(postJson(client, "/api/v1/auth/login",
                        "{\"email\":\"" + email + "\",\"password\":\"Wrong-Password-12345!\"}", csrf),
                401, "INVALID_CREDENTIALS");

        // DISABLED, PURGING, PURGED accounts all fail with generic 401 INVALID_CREDENTIALS
        for (String status : new String[]{"DISABLED", "PURGING", "PURGED"}) {
            rateLimiter.clearAll();
            setAccountStatus(email, status);
            assertProblem(postJson(client, "/api/v1/auth/login",
                            "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrf),
                    401, "INVALID_CREDENTIALS");
        }
    }

    @Test
    void shouldInvalidateActiveSessionImmediatelyWhenAccountIsDisabled() throws Exception {
        HttpClient client = newCookieClient(new CookieManager());
        String csrf = fetchCsrf(client);
        String email = uniqueEmail("disable-live");
        registerUser(client, csrf, email, VALID_PASSWORD);

        assertEquals(200, postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrf).statusCode());
        assertEquals(200, sendGet(client, "/api/v1/auth/me").statusCode());

        // Disable account in PostgreSQL -> next /me MUST reject immediately with 401
        setAccountStatus(email, "DISABLED");
        assertProblem(sendGet(client, "/api/v1/auth/me"), 401, "UNAUTHORIZED");
    }

    @Test
    void shouldEnforceLoginRateLimitFiveAttemptsPerFifteenMinutes() throws Exception {
        HttpClient client = newCookieClient(new CookieManager());
        String csrf = fetchCsrf(client);
        String email = uniqueEmail("login-limit");
        registerUser(client, csrf, email, VALID_PASSWORD);

        String wrongPayload = "{\"email\":\"" + email + "\",\"password\":\"Wrong-Password-000!\"}";
        for (int i = 0; i < 5; i++) {
            assertProblem(postJson(client, "/api/v1/auth/login", wrongPayload, csrf), 401, "INVALID_CREDENTIALS");
        }

        // 6th attempt blocked with 429 even with correct password
        HttpResponse<String> blocked = postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrf);
        assertProblem(blocked, 429, "RATE_LIMIT_EXCEEDED");
        assertTrue(blocked.headers().firstValue("Retry-After").isPresent());

        // After window reset, valid credentials succeed again
        rateLimiter.clearAll();
        assertEquals(200, postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrf).statusCode());
    }

    @Test
    void shouldIsolateTwoUsersRejectMalformedLoginAndRejectMissingCsrf() throws Exception {
        HttpClient clientA = newCookieClient(new CookieManager());
        HttpClient clientB = newCookieClient(new CookieManager());
        String csrfA = fetchCsrf(clientA);
        String csrfB = fetchCsrf(clientB);
        String emailA = uniqueEmail("user-a");
        String emailB = uniqueEmail("user-b");
        registerUser(clientA, csrfA, emailA, VALID_PASSWORD);
        registerUser(clientB, csrfB, emailB, VALID_PASSWORD);

        assertEquals(200, postJson(clientA, "/api/v1/auth/login",
                "{\"email\":\"" + emailA + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrfA).statusCode());
        assertEquals(200, postJson(clientB, "/api/v1/auth/login",
                "{\"email\":\"" + emailB + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrfB).statusCode());

        assertEquals(emailA, objectMapper.readTree(sendGet(clientA, "/api/v1/auth/me").body()).get("email").asText());
        assertEquals(emailB, objectMapper.readTree(sendGet(clientB, "/api/v1/auth/me").body()).get("email").asText());

        // Missing CSRF and malformed JSON
        assertProblem(postJson(clientA, "/api/v1/auth/login",
                "{\"email\":\"" + emailA + "\",\"password\":\"" + VALID_PASSWORD + "\"}", null), 403, "CSRF_INVALID");
        String freshCsrfA = fetchCsrf(clientA);
        assertProblem(postJson(clientA, "/api/v1/auth/login", "{bad-json", freshCsrfA), 400, "MALFORMED_REQUEST");
        assertProblem(postJson(clientA, "/api/v1/auth/logout", "", "wrong-token"), 403, "CSRF_INVALID");

        // Expired idle session row rejected immediately
        expireSessionInDatabase(emailA);
        assertProblem(sendGet(clientA, "/api/v1/auth/me"), 401, "UNAUTHORIZED");
    }

    // --- Helpers ---

    private void registerUser(HttpClient client, String csrf, String email, String password) throws Exception {
        HttpResponse<String> res = postJson(client, "/api/v1/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}", csrf);
        assertEquals(201, res.statusCode());
    }

    private void setAccountStatus(String email, String status) throws Exception {
        Instant now = Instant.now();
        String sql = "ACTIVE".equals(status)
                ? "UPDATE users SET account_status = 'ACTIVE', disabled_at = NULL, purge_after = NULL WHERE email = ?"
                : "UPDATE users SET account_status = ?, disabled_at = ?, purge_after = ? WHERE email = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            if ("ACTIVE".equals(status)) {
                ps.setString(1, email);
            } else {
                ps.setString(1, status);
                ps.setTimestamp(2, java.sql.Timestamp.from(now));
                ps.setTimestamp(3, java.sql.Timestamp.from(now.plus(Duration.ofDays(7))));
                ps.setString(4, email);
            }
            assertEquals(1, ps.executeUpdate());
        }
    }

    private void assertSessionRowExistsAndContainsNoPassword(String principalEmail, String rawPassword)
            throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT a.attribute_bytes FROM spring_session s " +
                             "JOIN spring_session_attributes a ON a.session_primary_id = s.primary_id " +
                             "WHERE s.principal_name = ?")) {
            ps.setString(1, principalEmail);
            try (ResultSet rs = ps.executeQuery()) {
                int attrCount = 0;
                while (rs.next()) {
                    attrCount++;
                    byte[] bytes = rs.getBytes("attribute_bytes");
                    String text = new String(bytes, StandardCharsets.ISO_8859_1);
                    assertFalse(text.contains(rawPassword), "Raw password must never exist in SPRING_SESSION_ATTRIBUTES");
                    assertFalse(text.contains("argon2id"), "Password hash must never exist in SPRING_SESSION_ATTRIBUTES");
                }
                assertTrue(attrCount >= 1, "Expected persisted Spring Session attributes for " + principalEmail);
            }
        }
    }

    private void expireSessionInDatabase(String principalEmail) throws Exception {
        // Spring Session JDBC checks last_access_time + max_inactive_interval for expiration
        // on lookup, while expiry_time indexes rows for the scheduled cleanup query.
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE spring_session SET last_access_time = 1, expiry_time = 1 WHERE principal_name = ?")) {
            ps.setString(1, principalEmail);
            assertTrue(ps.executeUpdate() >= 1);
        }
    }

    private String fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = sendGet(client, "/api/v1/auth/csrf");
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asText();
    }

    private HttpResponse<String> sendGet(HttpClient client, String path) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri(path)).GET().timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(HttpClient client, String path, String json, String csrfToken)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (csrfToken != null) {
            builder.header("X-XSRF-TOKEN", csrfToken);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertProblem(HttpResponse<String> res, int expectedStatus, String expectedErrorCode)
            throws Exception {
        assertEquals(expectedStatus, res.statusCode());
        assertTrue(res.headers().firstValue("Content-Type").orElse("")
                .startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE));
        JsonNode json = objectMapper.readTree(res.body());
        assertEquals(expectedErrorCode, json.get("errorCode").asText());
        assertEquals(res.headers().firstValue(CorrelationIdFilter.HEADER_NAME).orElse(""),
                json.get("correlationId").asText());
        assertFalse(res.body().toLowerCase(Locale.ROOT).contains("<html"));
    }

    private static String currentSessionCookieValue(CookieManager jar) {
        return jar.getCookieStore().getCookies().stream()
                .filter(c -> "SESSION".equals(c.getName()))
                .map(java.net.HttpCookie::getValue)
                .findFirst()
                .orElse(null);
    }

    private static HttpClient newCookieClient(CookieManager jar) {
        jar.setCookiePolicy(CookiePolicy.ACCEPT_ALL);
        return HttpClient.newBuilder()
                .cookieHandler(jar)
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static String uniqueEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
    }
}

package com.objectstorage;

import com.objectstorage.common.web.CorrelationIdFilter;
import com.objectstorage.identity.EncodedPassword;
import com.objectstorage.identity.InMemoryRateLimiter;
import com.objectstorage.identity.PasswordHasher;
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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end HTTP integration tests for GET /api/v1/auth/csrf and POST /api/v1/auth/register
 * using cookie-aware HTTP clients and a real PostgreSQL 17 Testcontainer.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@TestPropertySource(properties = "server.servlet.session.cookie.secure=false")
class RegistrationApiIntegrationTest {

    private static final long TWO_GIB = 2_147_483_648L;
    private static final String VALID_PASSWORD = "Correct-Horse-Battery-Staple-99!";

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PasswordHasher passwordHasher;

    @Autowired
    private InMemoryRateLimiter rateLimiter;

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void clearRateLimiter() {
        rateLimiter.clearAll();
    }

    @Test
    void shouldIssueSessionBoundCsrfTokenAndRegisterUserAtomicallyWithoutAutoLogin() throws Exception {
        HttpClient client = newCookieClient();
        CsrfBundle csrf = fetchCsrf(client);

        assertEquals("X-XSRF-TOKEN", csrf.headerName());
        assertNotNull(csrf.token());
        assertFalse(csrf.token().isBlank());
        assertTrue(csrf.cacheControl().contains("no-store"));

        String rawEmail = "  " + uniqueEmail("RegApi").toUpperCase(Locale.ROOT) + "  ";
        String expectedEmail = rawEmail.trim().toLowerCase(Locale.ROOT);
        String body = "{\"email\":\"" + rawEmail + "\",\"password\":\"" + VALID_PASSWORD + "\"}";

        HttpResponse<String> response = postJson(client, "/api/v1/auth/register", body, csrf.token());
        assertEquals(201, response.statusCode());
        assertFalse(response.body().contains(VALID_PASSWORD));
        assertFalse(response.body().contains("passwordHash"));
        assertFalse(response.body().contains("argon2"));
        assertFalse(response.body().contains("maxQuotaBytes"));

        JsonNode json = objectMapper.readTree(response.body());
        UUID userId = UUID.fromString(json.get("userId").asText());
        assertEquals(expectedEmail, json.get("email").asText());
        assertEquals("ACTIVE", json.get("accountStatus").asText());
        assertTrue(json.hasNonNull("createdAt"));

        // Registration must NOT automatically authenticate the caller.
        HttpResponse<String> meRes = client.send(
                HttpRequest.newBuilder(uri("/api/v1/auth/me")).GET().timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, meRes.statusCode());

        // Verify persisted user + default 2 GiB quota and Argon2id hash via fresh JDBC connection.
        String storedHash;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT u.email, u.password_hash, u.account_status, q.max_quota_bytes, " +
                             "q.active_bytes, q.historical_bytes, q.recycle_bin_bytes, " +
                             "q.pending_cleanup_bytes, q.reserved_bytes " +
                             "FROM users u JOIN storage_quotas q ON q.user_id = u.user_id WHERE u.user_id = ?")) {
            ps.setObject(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(expectedEmail, rs.getString("email"));
                assertEquals("ACTIVE", rs.getString("account_status"));
                storedHash = rs.getString("password_hash");
                assertEquals(TWO_GIB, rs.getLong("max_quota_bytes"));
                assertEquals(0L, rs.getLong("active_bytes"));
                assertEquals(0L, rs.getLong("historical_bytes"));
                assertEquals(0L, rs.getLong("recycle_bin_bytes"));
                assertEquals(0L, rs.getLong("pending_cleanup_bytes"));
                assertEquals(0L, rs.getLong("reserved_bytes"));
                assertFalse(rs.next());
            }
        }
        assertNotEquals(VALID_PASSWORD, storedHash);
        assertTrue(passwordHasher.matches(VALID_PASSWORD, new EncodedPassword(storedHash)));
    }

    @Test
    void shouldRejectExactAndCaseVariantDuplicatesWith409ProblemDetail() throws Exception {
        HttpClient client = newCookieClient();
        CsrfBundle csrf = fetchCsrf(client);
        String email = uniqueEmail("dup-api");
        String payload = "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}";

        assertEquals(201, postJson(client, "/api/v1/auth/register", payload, csrf.token()).statusCode());

        assertProblem(postJson(client, "/api/v1/auth/register", payload, csrf.token()), 409, "DUPLICATE_EMAIL");
        String upperPayload = "{\"email\":\"" + email.toUpperCase(Locale.ROOT) + "\",\"password\":\"" + VALID_PASSWORD + "\"}";
        assertProblem(postJson(client, "/api/v1/auth/register", upperPayload, csrf.token()), 409, "DUPLICATE_EMAIL");

        assertEquals(1, countUsersByEmail(email));
    }

    @Test
    void shouldRejectInvalidFieldsOversizedInputsAndMalformedJsonWithoutEchoingPassword() throws Exception {
        HttpClient client = newCookieClient();
        CsrfBundle csrf = fetchCsrf(client);
        String badPw = "short-pw";
        String overlongPw = "x".repeat(129);
        String overlongEmail = "a".repeat(315) + "@ex.com";

        String[] validationPayloads = {
                "{\"password\":\"" + VALID_PASSWORD + "\"}",
                "{\"email\":\"not-an-email\",\"password\":\"" + VALID_PASSWORD + "\"}",
                "{\"email\":\"" + uniqueEmail("nopw") + "\"}",
                "{\"email\":\"" + uniqueEmail("short") + "\",\"password\":\"" + badPw + "\"}",
                "{\"email\":\"" + uniqueEmail("longpw") + "\",\"password\":\"" + overlongPw + "\"}",
                "{\"email\":\"" + overlongEmail + "\",\"password\":\"" + VALID_PASSWORD + "\"}"
        };
        for (String p : validationPayloads) {
            HttpResponse<String> res = postJson(client, "/api/v1/auth/register", p, csrf.token());
            assertProblem(res, 400, "VALIDATION_FAILED");
            assertFalse(res.body().contains(badPw));
            assertFalse(res.body().contains(overlongPw));
            assertFalse(res.body().contains(VALID_PASSWORD));
        }

        assertProblem(postJson(client, "/api/v1/auth/register", "{not-json", csrf.token()),
                400, "MALFORMED_REQUEST");
        assertFalse(new RegistrationController.RegisterRequest("a@b.com", VALID_PASSWORD)
                .toString().contains(VALID_PASSWORD));
    }

    @Test
    void shouldRejectMissingIncorrectAndCrossSessionCsrfTokens() throws Exception {
        HttpClient clientA = newCookieClient();
        HttpClient clientB = newCookieClient();
        CsrfBundle csrfA = fetchCsrf(clientA);
        fetchCsrf(clientB);

        String body = "{\"email\":\"" + uniqueEmail("csrf-neg") + "\",\"password\":\"" + VALID_PASSWORD + "\"}";

        assertProblem(postJson(clientA, "/api/v1/auth/register", body, null), 403, "CSRF_INVALID");
        assertProblem(postJson(clientA, "/api/v1/auth/register", body, "bogus-csrf-token"), 403, "CSRF_INVALID");
        // Token issued to Session A must NOT validate under Session B!
        assertProblem(postJson(clientB, "/api/v1/auth/register", body, csrfA.token()), 403, "CSRF_INVALID");
    }

    @Test
    void shouldEnforceRegistrationRateLimitWith429AndRetryAfter() throws Exception {
        HttpClient client = newCookieClient();
        CsrfBundle csrf = fetchCsrf(client);

        // Pre-fill the fixed window deterministically (zero Thread.sleep).
        for (int i = 0; i < RegistrationController.REGISTER_MAX_ATTEMPTS_PER_WINDOW; i++) {
            assertTrue(rateLimiter.tryConsume(
                    "register:ip:127.0.0.1",
                    RegistrationController.REGISTER_MAX_ATTEMPTS_PER_WINDOW,
                    RegistrationController.REGISTER_WINDOW).allowed());
        }

        String body = "{\"email\":\"" + uniqueEmail("ratelim") + "\",\"password\":\"" + VALID_PASSWORD + "\"}";
        HttpResponse<String> res = postJson(client, "/api/v1/auth/register", body, csrf.token());
        assertProblem(res, 429, "RATE_LIMIT_EXCEEDED");
        assertTrue(res.headers().firstValue("Retry-After").isPresent());
    }

    @Test
    void shouldSerializeConcurrentHttpRegistrationsForSameEmail() throws Exception {
        String email = uniqueEmail("conc-http");
        HttpClient clientA = newCookieClient();
        HttpClient clientB = newCookieClient();
        CsrfBundle csrfA = fetchCsrf(clientA);
        CsrfBundle csrfB = fetchCsrf(clientB);
        String bodyA = "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}";
        String bodyB = "{\"email\":\"" + email.toUpperCase(Locale.ROOT) + "\",\"password\":\"" + VALID_PASSWORD + "\"}";

        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<HttpResponse<String>> fA = pool.submit(() -> {
                startGate.await(5, TimeUnit.SECONDS);
                return postJson(clientA, "/api/v1/auth/register", bodyA, csrfA.token());
            });
            Future<HttpResponse<String>> fB = pool.submit(() -> {
                startGate.await(5, TimeUnit.SECONDS);
                return postJson(clientB, "/api/v1/auth/register", bodyB, csrfB.token());
            });
            startGate.countDown();
            HttpResponse<String> rA = fA.get(15, TimeUnit.SECONDS);
            HttpResponse<String> rB = fB.get(15, TimeUnit.SECONDS);

            int createdCount = (rA.statusCode() == 201 ? 1 : 0) + (rB.statusCode() == 201 ? 1 : 0);
            int conflictCount = (rA.statusCode() == 409 ? 1 : 0) + (rB.statusCode() == 409 ? 1 : 0);
            assertEquals(1, createdCount, "Expected one 201, got " + rA.statusCode() + " and " + rB.statusCode());
            assertEquals(1, conflictCount, "Expected one 409, got " + rA.statusCode() + " and " + rB.statusCode());
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        assertEquals(1, countUsersByEmail(email));
        assertEquals(0, countOrphanQuotas());
    }

    // --- Helpers ---

    private record CsrfBundle(String headerName, String token, String cacheControl) {
    }

    private CsrfBundle fetchCsrf(HttpClient client) throws Exception {
        HttpResponse<String> res = client.send(
                HttpRequest.newBuilder(uri("/api/v1/auth/csrf"))
                        .GET()
                        .timeout(Duration.ofSeconds(10))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode());
        JsonNode json = objectMapper.readTree(res.body());
        return new CsrfBundle(
                json.get("headerName").asText(),
                json.get("token").asText(),
                res.headers().firstValue("Cache-Control").orElse(""));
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
    }

    private int countUsersByEmail(String email) throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM users WHERE email = ?")) {
            ps.setString(1, email);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private int countOrphanQuotas() throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM storage_quotas q " +
                             "LEFT JOIN users u ON u.user_id = q.user_id WHERE u.user_id IS NULL")) {
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private HttpClient newCookieClient() {
        CookieManager cookieManager = new CookieManager();
        cookieManager.setCookiePolicy(CookiePolicy.ACCEPT_ALL);
        return HttpClient.newBuilder()
                .cookieHandler(cookieManager)
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static String uniqueEmail(String prefix) {
        return prefix.toLowerCase(Locale.ROOT) + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
    }
}

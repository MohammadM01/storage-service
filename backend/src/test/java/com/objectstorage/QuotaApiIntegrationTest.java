package com.objectstorage;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.objectstorage.common.web.CorrelationIdFilter;
import com.objectstorage.identity.InMemoryRateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real HTTP + PostgreSQL 17 integration tests for GET /api/v1/quota verifying exact byte
 * accounting, read-only non-locking SQL, owner isolation, session/account enforcement, and
 * safe handling of missing quota rows.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@TestPropertySource(properties = "server.servlet.session.cookie.secure=false")
class QuotaApiIntegrationTest {

    private static final long MIB = 1024L * 1024L;
    private static final long TWO_GIB = 2_147_483_648L;
    private static final String VALID_PASSWORD = "Quota-Api-Test-Password-88!";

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
    void shouldRejectAnonymousQuotaLookupWith401ProblemDetail() throws Exception {
        HttpClient client = newCookieClient();
        HttpResponse<String> res = sendGet(client, "/api/v1/quota");
        assertProblem(res, 401, "UNAUTHORIZED");
    }

    @Test
    void shouldReturnDefaultTwoGiBSummaryForNewUserWithSingleReadOnlySelect() throws Exception {
        HttpClient client = newCookieClient();
        String email = uniqueEmail("quota-new");
        registerAndLogin(client, email);

        Logger sqlLogger = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Level prevLevel = sqlLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        sqlLogger.addAppender(appender);
        sqlLogger.setLevel(Level.DEBUG);
        HttpResponse<String> res;
        try {
            res = sendGet(client, "/api/v1/quota");
        } finally {
            sqlLogger.detachAppender(appender);
            sqlLogger.setLevel(prevLevel);
            appender.stop();
        }

        assertEquals(200, res.statusCode());
        assertTrue(res.headers().firstValue("Content-Type").orElse("").startsWith(MediaType.APPLICATION_JSON_VALUE));
        System.out.println("[VERIFIED QUOTA API RESPONSE] " + res.body());

        JsonNode json = objectMapper.readTree(res.body());
        assertEquals(5, json.size(), "Contract specifies exactly 5 JSON fields");
        assertEquals(TWO_GIB, json.get("limitBytes").asLong());
        assertEquals(0L, json.get("committedBytes").asLong());
        assertEquals(0L, json.get("reservedBytes").asLong());
        assertEquals(TWO_GIB, json.get("availableBytes").asLong());
        assertTrue(json.hasNonNull("updatedAt"));
        assertFalse(res.body().contains("userId"));
        assertFalse(res.body().contains("activeBytes"));

        // Confirm quota lookup executed a single plain SELECT without any row lock or UPDATE
        List<String> quotaSql = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(s -> s.toLowerCase(Locale.ROOT).contains("storage_quotas"))
                .toList();
        assertEquals(1, quotaSql.size(), "Expected 1 SELECT on storage_quotas, got: " + quotaSql);
        String sqlLower = quotaSql.get(0).toLowerCase(Locale.ROOT);
        assertTrue(sqlLower.startsWith("select "));
        assertFalse(sqlLower.contains("for update"));
        assertFalse(sqlLower.contains("for no key update"));
        System.out.println("[VERIFIED QUOTA API SQL] " + quotaSql.get(0));
    }

    @Test
    void shouldCalculateExactApprovedFiveBucketScenarioAndFullQuotaInBytes() throws Exception {
        // Worked scenario:
        // Max = 2,048 MiB, Active = 600, Historical = 250, Recycle bin = 300, Pending cleanup = 150, Reserved = 248
        // Expected committed = 1,300 MiB, reserved = 248 MiB, total accounted = 1,548 MiB, available = 500 MiB
        HttpClient client = newCookieClient();
        String email = uniqueEmail("quota-scenario");
        UUID userId = registerAndLogin(client, email);

        updateBuckets(userId, 600L * MIB, 250L * MIB, 300L * MIB, 150L * MIB, 248L * MIB);

        HttpResponse<String> res = sendGet(client, "/api/v1/quota");
        assertEquals(200, res.statusCode());
        JsonNode json = objectMapper.readTree(res.body());
        assertEquals(2048L * MIB, json.get("limitBytes").asLong());
        assertEquals(1300L * MIB, json.get("committedBytes").asLong());
        assertEquals(248L * MIB, json.get("reservedBytes").asLong());
        assertEquals(500L * MIB, json.get("availableBytes").asLong());

        // Verify GET did not mutate persisted counters
        assertBucketTotalsUnchanged(userId, 600L * MIB, 250L * MIB, 300L * MIB, 150L * MIB, 248L * MIB);

        // Exactly full quota -> 0 available bytes
        updateBuckets(userId, 1000L * MIB, 500L * MIB, 300L * MIB, 148L * MIB, 100L * MIB);
        JsonNode fullJson = objectMapper.readTree(sendGet(client, "/api/v1/quota").body());
        assertEquals(TWO_GIB, fullJson.get("limitBytes").asLong());
        assertEquals(1948L * MIB, fullJson.get("committedBytes").asLong());
        assertEquals(100L * MIB, fullJson.get("reservedBytes").asLong());
        assertEquals(0L, fullJson.get("availableBytes").asLong());
    }

    @Test
    void shouldIsolateTwoUsersAndIgnoreClientSuppliedUserId() throws Exception {
        HttpClient clientA = newCookieClient();
        HttpClient clientB = newCookieClient();
        UUID userA = registerAndLogin(clientA, uniqueEmail("quota-a"));
        UUID userB = registerAndLogin(clientB, uniqueEmail("quota-b"));

        updateBuckets(userA, 100L * MIB, 0L, 0L, 0L, 50L * MIB);
        updateBuckets(userB, 800L * MIB, 0L, 0L, 0L, 20L * MIB);

        // Attempting to pass User B's ID as query param or header must be ignored completely
        HttpResponse<String> spoofed = clientA.send(
                HttpRequest.newBuilder(uri("/api/v1/quota?userId=" + userB))
                        .header("X-User-Id", userB.toString())
                        .GET()
                        .timeout(Duration.ofSeconds(10))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, spoofed.statusCode());
        JsonNode jsonA = objectMapper.readTree(spoofed.body());
        assertEquals(100L * MIB, jsonA.get("committedBytes").asLong());
        assertEquals(50L * MIB, jsonA.get("reservedBytes").asLong());
        assertEquals(TWO_GIB - 150L * MIB, jsonA.get("availableBytes").asLong());

        JsonNode jsonB = objectMapper.readTree(sendGet(clientB, "/api/v1/quota").body());
        assertEquals(800L * MIB, jsonB.get("committedBytes").asLong());
        assertEquals(20L * MIB, jsonB.get("reservedBytes").asLong());
        assertEquals(TWO_GIB - 820L * MIB, jsonB.get("availableBytes").asLong());
    }

    @Test
    void shouldRejectExpiredLoggedOutDisabledSessionsAndFailSafelyOnMissingQuotaRow() throws Exception {
        HttpClient client = newCookieClient();
        String email = uniqueEmail("quota-auth");
        UUID userId = registerAndLogin(client, email);

        // Logged out session -> 401
        String csrf = fetchCsrf(client);
        assertEquals(204, postJson(client, "/api/v1/auth/logout", "", csrf).statusCode());
        assertProblem(sendGet(client, "/api/v1/quota"), 401, "UNAUTHORIZED");

        // Re-login then expire idle session -> 401
        csrf = fetchCsrf(client);
        assertEquals(200, postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrf).statusCode());
        expireSessionInDatabase(email);
        assertProblem(sendGet(client, "/api/v1/quota"), 401, "UNAUTHORIZED");

        // Re-login then disable account -> 401
        rateLimiter.clearAll();
        csrf = fetchCsrf(client);
        assertEquals(200, postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrf).statusCode());
        setDisabled(userId);
        assertProblem(sendGet(client, "/api/v1/quota"), 401, "UNAUTHORIZED");

        // Re-activate, delete quota row (simulate corrupted state) -> 500 INTERNAL_ERROR without auto-creating!
        setActive(userId);
        deleteQuotaRow(userId);
        csrf = fetchCsrf(client);
        assertEquals(200, postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrf).statusCode());
        HttpResponse<String> missingRes = sendGet(client, "/api/v1/quota");
        assertProblem(missingRes, 500, "INTERNAL_ERROR");
        assertFalse(missingRes.body().contains("storage_quotas"));
        assertFalse(missingRes.body().contains(userId.toString()));
        assertEquals(0, countQuotaRows(userId), "GET /api/v1/quota must never auto-create missing quota rows");
    }

    // --- Helpers ---

    private UUID registerAndLogin(HttpClient client, String email) throws Exception {
        String csrf = fetchCsrf(client);
        HttpResponse<String> reg = postJson(client, "/api/v1/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrf);
        assertEquals(201, reg.statusCode());
        UUID userId = UUID.fromString(objectMapper.readTree(reg.body()).get("userId").asText());

        HttpResponse<String> login = postJson(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrf);
        assertEquals(200, login.statusCode());
        return userId;
    }

    private void updateBuckets(UUID userId, long active, long historical, long recycleBin, long pending, long reserved)
            throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE storage_quotas SET active_bytes = ?, historical_bytes = ?, recycle_bin_bytes = ?, " +
                             "pending_cleanup_bytes = ?, reserved_bytes = ? WHERE user_id = ?")) {
            ps.setLong(1, active);
            ps.setLong(2, historical);
            ps.setLong(3, recycleBin);
            ps.setLong(4, pending);
            ps.setLong(5, reserved);
            ps.setObject(6, userId);
            assertEquals(1, ps.executeUpdate());
        }
    }

    private void assertBucketTotalsUnchanged(UUID userId, long active, long historical, long recycleBin,
                                             long pending, long reserved) throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT active_bytes, historical_bytes, recycle_bin_bytes, pending_cleanup_bytes, reserved_bytes " +
                             "FROM storage_quotas WHERE user_id = ?")) {
            ps.setObject(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(active, rs.getLong("active_bytes"));
                assertEquals(historical, rs.getLong("historical_bytes"));
                assertEquals(recycleBin, rs.getLong("recycle_bin_bytes"));
                assertEquals(pending, rs.getLong("pending_cleanup_bytes"));
                assertEquals(reserved, rs.getLong("reserved_bytes"));
            }
        }
    }

    private void expireSessionInDatabase(String email) throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE spring_session SET last_access_time = 1, expiry_time = 1 WHERE principal_name = ?")) {
            ps.setString(1, email);
            assertTrue(ps.executeUpdate() >= 1);
        }
    }

    private void setDisabled(UUID userId) throws Exception {
        Instant now = Instant.now();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE users SET account_status = 'DISABLED', disabled_at = ?, purge_after = ? WHERE user_id = ?")) {
            ps.setTimestamp(1, java.sql.Timestamp.from(now));
            ps.setTimestamp(2, java.sql.Timestamp.from(now.plus(Duration.ofDays(7))));
            ps.setObject(3, userId);
            assertEquals(1, ps.executeUpdate());
        }
    }

    private void setActive(UUID userId) throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE users SET account_status = 'ACTIVE', disabled_at = NULL, purge_after = NULL WHERE user_id = ?")) {
            ps.setObject(1, userId);
            assertEquals(1, ps.executeUpdate());
        }
    }

    private void deleteQuotaRow(UUID userId) throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM storage_quotas WHERE user_id = ?")) {
            ps.setObject(1, userId);
            assertEquals(1, ps.executeUpdate());
        }
    }

    private int countQuotaRows(UUID userId) throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM storage_quotas WHERE user_id = ?")) {
            ps.setObject(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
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
    }

    private static HttpClient newCookieClient() {
        CookieManager jar = new CookieManager();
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

package com.objectstorage;

import com.objectstorage.identity.RateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real HTTP + PostgreSQL 17 integration test for GET /api/v1/workspace/bootstrap verifying
 * exact 5-bucket quota math, pinned folder JSON deserialization, unread notifications count,
 * admin pending count scoping, and anonymous 401 enforcement.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
@TestPropertySource(properties = "server.servlet.session.cookie.secure=false")
class WorkspaceBootstrapIntegrationTest {

    private static final String VALID_PASSWORD = "Bootstrap-Test-Password-99!";

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RateLimiter rateLimiter;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void clearRateLimits() {
        rateLimiter.clearAll();
    }

    @Test
    void shouldRejectAnonymousBootstrapWith401() throws Exception {
        HttpClient client = newCookieClient();
        HttpResponse<String> res = sendGet(client, "/api/v1/workspace/bootstrap");
        assertEquals(401, res.statusCode());
    }

    @Test
    void shouldReturnCompositeBootstrapWithExactQuotaPinnedFoldersAndUnreadCounts() throws Exception {
        HttpClient client = newCookieClient();
        String email = "bootstrap-" + UUID.randomUUID() + "@example.test";
        UUID userId = registerVerifyAndLogin(client, email);

        // Seed all 5 quota buckets directly to verify exact SQL column names and summation.
        jdbcTemplate.update("""
                UPDATE storage_quotas
                SET active_bytes = 100,
                    historical_bytes = 200,
                    recycle_bin_bytes = 300,
                    pending_cleanup_bytes = 400,
                    reserved_bytes = 50
                WHERE user_id = ?
                """, userId);

        // Create a root folder + nested child folder, pin and star the nested folder.
        UUID rootId = createFolder(client, "ParentRoot", null);
        UUID childId = createFolder(client, "PinnedLeaf", rootId);
        HttpResponse<String> pinRes = sendPut(client, "/api/v1/pinned-folders/" + childId, "");
        assertEquals(200, pinRes.statusCode(), "Pin folder failed: " + pinRes.body());
        HttpResponse<String> starRes = sendPut(client, "/api/v1/starred/FOLDER/" + childId, "");
        assertEquals(204, starRes.statusCode(), "Star folder failed: " + starRes.body());

        // Seed one unread notification and one read notification on top of any login notification.
        long baselineUnread = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM user_notifications WHERE user_id = ? AND is_read = FALSE",
                Long.class, userId);
        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update("""
                INSERT INTO user_notifications
                    (notification_id, user_id, event_type, severity, title, message, is_read, created_at)
                VALUES (?, ?, 'NEW_LOGIN', 'INFO', 'Unread test', 'Msg 1', FALSE, ?),
                       (?, ?, 'NEW_LOGIN', 'INFO', 'Read test', 'Msg 2', TRUE, ?)
                """, UUID.randomUUID(), userId, now, UUID.randomUUID(), userId, now);

        HttpResponse<String> res = sendGet(client, "/api/v1/workspace/bootstrap");
        assertEquals(200, res.statusCode(), "Bootstrap failed: " + res.body());

        JsonNode body = objectMapper.readTree(res.body());
        JsonNode quota = body.get("quota");
        assertEquals(1000L, quota.get("committedBytes").asLong());
        assertEquals(50L, quota.get("reservedBytes").asLong());
        assertEquals(quota.get("limitBytes").asLong() - 1050L, quota.get("availableBytes").asLong());

        assertEquals(baselineUnread + 1L, body.get("unreadNotifications").asLong());
        assertEquals(0L, body.get("pendingApprovals").asLong());
        assertTrue(body.get("transferConfig").has("directOnlyTransfers"));

        JsonNode pinned = body.get("pinnedFolders");
        assertEquals(1, pinned.size());
        JsonNode p0 = pinned.get(0);
        assertEquals(childId.toString(), p0.get("folderId").asString());
        assertEquals("PinnedLeaf", p0.get("displayName").asString());
        assertEquals("ParentRoot", p0.get("locationLabel").asString());
        assertTrue(p0.get("starred").asBoolean());
        assertFalse(p0.get("pinnedAt").asString().isBlank());
    }

    private UUID registerVerifyAndLogin(HttpClient client, String email) throws Exception {
        String csrf = fetchCsrfToken(client);
        HttpResponse<String> reg = sendPost(client, "/api/v1/auth/register",
                "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrf);
        assertEquals(201, reg.statusCode(), "Register failed: " + reg.body());
        UUID userId = UUID.fromString(objectMapper.readTree(reg.body()).get("userId").asString());
        HttpResponse<String> login = sendPost(client, "/api/v1/auth/login",
                "{\"email\":\"" + email + "\",\"password\":\"" + VALID_PASSWORD + "\"}", csrf);
        assertEquals(200, login.statusCode(), "Login failed: " + login.body());
        return userId;
    }

    private UUID createFolder(HttpClient client, String name, UUID parentId) throws Exception {
        String csrf = fetchCsrfToken(client);
        String parentJson = parentId == null ? "null" : "\"" + parentId + "\"";
        HttpResponse<String> res = sendPost(client, "/api/v1/folders",
                "{\"name\":\"" + name + "\",\"parentFolderId\":" + parentJson + "}", csrf);
        assertEquals(201, res.statusCode(), "Create folder failed: " + res.body());
        return UUID.fromString(objectMapper.readTree(res.body()).get("folderId").asString());
    }

    private HttpClient newCookieClient() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .build();
    }

    private String fetchCsrfToken(HttpClient client) throws Exception {
        HttpResponse<String> res = sendGet(client, "/api/v1/auth/csrf");
        assertEquals(200, res.statusCode());
        return objectMapper.readTree(res.body()).get("token").asString();
    }

    private HttpResponse<String> sendGet(HttpClient client, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendPost(HttpClient client, String path, String json) throws Exception {
        return sendPost(client, path, json, fetchCsrfToken(client));
    }

    private HttpResponse<String> sendPost(HttpClient client, String path, String json, String csrf) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendPut(HttpClient client, String path, String json) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-XSRF-TOKEN", fetchCsrfToken(client))
                .PUT(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }
}

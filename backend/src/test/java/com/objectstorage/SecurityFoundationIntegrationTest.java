package com.objectstorage;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.session.SessionRepository;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real embedded HTTP server integration tests verifying Spring Security 7.2 defaults:
 * public safe health check only, 401 without HTML redirect or Basic challenge, active CSRF (403),
 * no auto-generated development user, secure response headers, and Spring Session JDBC wiring.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
class SecurityFoundationIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private UserDetailsService userDetailsService;

    @Autowired
    private SessionRepository<?> sessionRepository;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Test
    void shouldAllowHealthEndpointWithSafePayloadAndSecurityHeaders() throws Exception {
        HttpResponse<String> response = sendGet("/actuator/health", null);

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"status\":\"UP\""));
        assertFalse(response.body().contains("\"components\""));
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElse(""));
        assertEquals("DENY", response.headers().firstValue("X-Frame-Options").orElse(""));
    }

    @Test
    void shouldRejectUnauthenticatedProtectedAndActuatorRoutesWith401AndNoRedirectOrBasic() throws Exception {
        String[] protectedPaths = {
                "/api/v1/files",
                "/api/v1/auth/me",
                "/login",
                "/actuator/env",
                "/actuator/beans",
                "/actuator/info"
        };
        for (String path : protectedPaths) {
            HttpResponse<String> response = sendGet(path, null);
            assertEquals(401, response.statusCode(), "Expected 401 for anonymous GET " + path);
            assertTrue(response.headers().firstValue("Location").isEmpty(),
                    "Must not redirect to HTML login page for " + path);
            assertTrue(response.headers().firstValue("WWW-Authenticate").isEmpty(),
                    "Must not issue HTTP Basic challenge for " + path);
            assertFalse(response.body().toLowerCase().contains("<html"),
                    "Must not return default HTML login page for " + path);
        }
    }

    @Test
    void shouldDisableHttpBasicAndGeneratedDefaultUser() throws Exception {
        String basicToken = Base64.getEncoder().encodeToString("user:password".getBytes());
        HttpResponse<String> response = sendGet("/api/v1/files", "Basic " + basicToken);

        assertEquals(401, response.statusCode());
        assertTrue(response.headers().firstValue("WWW-Authenticate").isEmpty());
        assertThrows(UsernameNotFoundException.class, () -> userDetailsService.loadUserByUsername("user"));
    }

    @Test
    void shouldEnforceCsrfProtectionOnUnsafeRequestsWith403() throws Exception {
        HttpRequest postWithoutCsrf = HttpRequest.newBuilder(uri("/api/v1/auth/register"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        HttpResponse<String> response = client.send(postWithoutCsrf, HttpResponse.BodyHandlers.ofString());

        assertEquals(403, response.statusCode(), "Expected 403 from CsrfFilter when CSRF token is missing");

        HttpRequest loginPostWithoutCsrf = HttpRequest.newBuilder(uri("/login"))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> loginResponse = client.send(loginPostWithoutCsrf, HttpResponse.BodyHandlers.ofString());
        assertEquals(403, loginResponse.statusCode());
    }

    @Test
    void shouldEmitSecureProductionSessionCookieAttributesOnCsrfEndpoint() throws Exception {
        HttpResponse<String> response = sendGet("/api/v1/auth/csrf", null);
        assertEquals(200, response.statusCode());
        String setCookie = response.headers().allValues("Set-Cookie").stream()
                .filter(c -> c.startsWith("SESSION="))
                .findFirst()
                .orElse("");
        assertFalse(setCookie.isEmpty(), "Expected SESSION Set-Cookie header");
        assertTrue(setCookie.contains("HttpOnly"), "Cookie must include HttpOnly");
        assertTrue(setCookie.contains("Secure"), "Production default cookie must include Secure");
        assertTrue(setCookie.contains("SameSite=Lax"), "Cookie must include SameSite=Lax");
        assertTrue(setCookie.contains("Path=/"), "Cookie must include Path=/");
    }

    @Test
    void shouldPreserveSpringSessionJdbcRepository() {
        assertInstanceOf(JdbcIndexedSessionRepository.class, sessionRepository);
    }

    private HttpResponse<String> sendGet(String path, String authHeader) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .timeout(Duration.ofSeconds(10))
                .GET();
        if (authHeader != null) {
            builder.header("Authorization", authHeader);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }
}

package com.objectstorage;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Starts the embedded web server on a random port with a real PostgreSQL 17 container and
 * verifies that Actuator exposes only safe health status without sensitive details.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainerConfiguration.class)
class HealthEndpointIntegrationTest {

    @LocalServerPort
    private int port;

    @Test
    void shouldExposeHealthEndpointReturningUpWithoutDetails() throws Exception {
        // Arrange
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/actuator/health"))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();

        // Act
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        // Assert
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"status\":\"UP\""),
                "Expected health payload to report UP, got: " + response.body());
        assertFalse(response.body().contains("\"components\""),
                "Health details must remain hidden when show-details=never");
    }
}

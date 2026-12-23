package com.objectstorage;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Verifies that the Spring Boot application context initializes cleanly with PostgreSQL 17.
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
class ObjectStorageApplicationTests {

    @Test
    void contextLoads() {
        // Fails automatically if auto-configuration, DataSource, Flyway, or JPA wiring fails.
    }
}

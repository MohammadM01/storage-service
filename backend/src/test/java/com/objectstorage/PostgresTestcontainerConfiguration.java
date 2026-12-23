package com.objectstorage;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Reusable Testcontainers configuration providing a pinned PostgreSQL 17 instance
 * via Spring Boot's {@link ServiceConnection}.
 *
 * Spring manages the container lifecycle per cached application context (start/stop)
 * with no shared static container instance and no manual lifecycle calls.
 */
@TestConfiguration(proxyBeanMethods = false)
public class PostgresTestcontainerConfiguration {

    static final String POSTGRES_IMAGE = "postgres:17.12-alpine";

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer(POSTGRES_IMAGE);
    }
}

package com.objectstorage;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stage 1B.1 integration tests verifying real PostgreSQL 17 connectivity, HikariCP pooling,
 * Flyway initialization (zero pending/failed migrations), and Hibernate/JPA configuration.
 *
 * Intentionally avoids any dummy business tables or empty migrations.
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
class DatabaseFoundationIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(DatabaseFoundationIntegrationTest.class);

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Flyway flyway;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private Environment environment;

    @Test
    void shouldConnectToRealPostgres17AndReturnOne() throws Exception {
        // Act & Assert
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {

            try (ResultSet rs = statement.executeQuery("SELECT 1")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }

            try (ResultSet versionRs = statement.executeQuery("SHOW server_version")) {
                assertTrue(versionRs.next());
                String serverVersion = versionRs.getString(1);
                log.info("Connected PostgreSQL server_version={}", serverVersion);
                assertTrue(serverVersion.startsWith("17."),
                        "Expected PostgreSQL 17.x, got: " + serverVersion);
            }
        }
    }

    @Test
    void shouldUseHikariConnectionPoolWithConfiguredDefaults() {
        // Assert
        HikariDataSource hikari = assertInstanceOf(HikariDataSource.class, dataSource);
        assertEquals("obstrix-hikari", hikari.getPoolName());
        assertEquals(10, hikari.getMaximumPoolSize());
        assertEquals(5000L, hikari.getConnectionTimeout());
        log.info("HikariCP pool={}, maxSize={}, minIdle={}, connTimeoutMs={}",
                hikari.getPoolName(), hikari.getMaximumPoolSize(),
                hikari.getMinimumIdle(), hikari.getConnectionTimeout());
    }

    @Test
    void shouldValidateFlywayWithoutPendingOrFailedMigrations() {
        // Assert: works both before and after V1–V5 migrations are introduced
        assertNotNull(flyway);
        assertDoesNotThrow(flyway::validate, "Flyway validation must succeed");
        MigrationInfo[] pending = flyway.info().pending();
        MigrationInfo[] all = flyway.info().all();
        boolean hasFailed = Arrays.stream(all)
                .anyMatch(info -> info.getState() == MigrationState.FAILED);

        assertEquals(0, pending.length, "Expected zero pending migrations");
        assertFalse(hasFailed, "Expected zero failed Flyway migrations");
        log.info("Flyway validated cleanly: locations={}, total={}, pending={}",
                Arrays.toString(flyway.getConfiguration().getLocations()), all.length, pending.length);
    }

    @Test
    void shouldInitializeHibernateWithValidateAndOpenInViewDisabled() {
        // Assert
        assertNotNull(entityManagerFactory);
        assertTrue(entityManagerFactory.isOpen());
        assertEquals("false", environment.getProperty("spring.jpa.open-in-view"));
        assertEquals("validate", environment.getProperty("spring.jpa.hibernate.ddl-auto"));
        assertEquals("UTC", environment.getProperty("spring.jpa.properties.hibernate.jdbc.time_zone"));
        log.info("Hibernate EntityManagerFactory open; ddl-auto=validate, open-in-view=false, time_zone=UTC");
    }
}

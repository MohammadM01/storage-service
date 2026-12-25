package com.objectstorage;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Entry point for the OBSTRIX modular-monolith backend.
 */
@SpringBootApplication
@EnableScheduling
public class ObjectStorageApplication {

    public static void main(String[] args) {
        ConfigurableApplicationContext ctx = SpringApplication.run(ObjectStorageApplication.class, args);
        boolean migrationOnly = ctx.getEnvironment().getProperty("app.migration-only", Boolean.class, false);
        if (migrationOnly) {
            int exitCode = SpringApplication.exit(ctx, () -> 0);
            System.exit(exitCode);
        }
    }
}

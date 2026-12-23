package com.objectstorage;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Entry point for the OBSTRIX modular-monolith backend.
 */
@SpringBootApplication
@EnableScheduling
public class ObjectStorageApplication {

    public static void main(String[] args) {
        SpringApplication.run(ObjectStorageApplication.class, args);
    }
}

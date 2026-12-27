package com.blinkut.catalog;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(CatalogApplication.Settings.class)
public class CatalogApplication {
    public static void main(String[] args) {
        SpringApplication.run(CatalogApplication.class, args);
    }

    // One generation selects a fresh database schema, cache namespace and Kafka group.
    @ConfigurationProperties("catalog")
    public record Settings(String generation) {
        public Settings {
            if (generation == null || !generation.matches("[a-z][a-z0-9_]{0,31}")) {
                throw new IllegalArgumentException("Use a lowercase catalog generation name up to 32 characters");
            }
        }
    }
}

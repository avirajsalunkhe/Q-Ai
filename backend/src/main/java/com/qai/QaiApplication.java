package com.qai;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Q-AI modular monolith entry point. Each top-level package under {@code com.qai} is a module; module
 * boundaries and allowed dependencies are documented in docs/ARCHITECTURE.md and enforced by ArchUnit tests.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class QaiApplication {

    public static void main(String[] args) {
        SpringApplication.run(QaiApplication.class, args);
    }
}

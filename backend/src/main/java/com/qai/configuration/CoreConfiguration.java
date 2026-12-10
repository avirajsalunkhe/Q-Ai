package com.qai.configuration;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Core beans. All time-dependent logic takes the {@link Clock} bean (always UTC) so it can be tested
 * deterministically. Scheduling runs on Spring Boot's task scheduler (pool size via spring.task.scheduling.*).
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class CoreConfiguration {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}

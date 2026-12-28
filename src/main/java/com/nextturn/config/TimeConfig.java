package com.nextturn.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * Provides the authoritative UTC+0 {@link Clock} bean for all backend time comparisons,
 * independent of the host OS or JVM default timezone.
 */
@Configuration
public class TimeConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}

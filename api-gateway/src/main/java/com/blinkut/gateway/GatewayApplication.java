package com.blinkut.gateway;

import io.lettuce.core.ClientOptions;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(GatewaySettings.class)
public class GatewayApplication {
    // Avoid building a backlog of admissions that might run after their callers have left.
    @Bean
    LettuceClientOptionsBuilderCustomizer boundRedisQueue() {
        return options -> options.requestQueueSize(512)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
    }

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}

package com.aegis.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.client.RestClient;

// This annotation tells the framework that this is a Spring Boot application
@SpringBootApplication
@EnableScheduling
public class AegisGatewayApplication {

    // The main method is the entry point of our Java application
    public static void main(String[] args) {
        // This line starts the embedded server and boots up the application
        SpringApplication.run(AegisGatewayApplication.class, args);
    }

    // Spring AI uses RestClient under the hood, but Spring Cloud Gateway is reactive.
    // We manually provide this bean so Spring AI can successfully initialize.
    @Bean
    public RestClient.Builder restClientBuilder() {
        return RestClient.builder();
    }
}

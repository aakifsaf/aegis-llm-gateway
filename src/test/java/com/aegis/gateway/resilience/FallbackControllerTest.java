package com.aegis.gateway.resilience;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.client.WebClient;

import static org.assertj.core.api.Assertions.assertThat;

class FallbackControllerTest {

    private FallbackController controller;

    @BeforeEach
    void setUp() {
        controller = new FallbackController(
                WebClient.builder(),
                new ObjectMapper(),
                new SimpleMeterRegistry(),
                "http://localhost:11434",
                "llama3"
        );
    }

    @Test
    void directExternalCallToFallbackIsForbidden() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/edge-fallback").body("{}")
        );

        var response = controller.handleFallback(exchange, "{}").block();

        assertThat(response).isNotNull();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void returns503WhenFallbackIsDisabledForResolvedProvider() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/edge-fallback").body("{\"model\":\"gpt-4o\"}")
        );
        exchange.getAttributes().put(
                org.springframework.cloud.gateway.support.ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR,
                new RuntimeException("upstream down")
        );
        exchange.getAttributes().put(
                com.aegis.gateway.routing.ProviderResolutionService.ATTR_RESOLVED_PROVIDER,
                new com.aegis.gateway.routing.ResolvedProvider(
                        "openai",
                        com.aegis.gateway.model.ProviderType.OPENAI_COMPATIBLE,
                        "https://api.openai.com",
                        "/v1/chat/completions",
                        "key",
                        "Authorization",
                        "Bearer ",
                        "gpt-4o",
                        "disabled",
                        null
                )
        );

        var response = controller.handleFallback(exchange, "{\"model\":\"gpt-4o\"}").block();

        assertThat(response).isNotNull();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }
}

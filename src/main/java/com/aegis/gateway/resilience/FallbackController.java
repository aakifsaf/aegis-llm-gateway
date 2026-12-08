package com.aegis.gateway.resilience;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;

// @RestController tells Spring this class handles HTTP requests
@RestController
public class FallbackController {

    private static final Logger log = LoggerFactory.getLogger(FallbackController.class);

    // WebClient is Spring's modern HTTP client for making outgoing requests
    private final WebClient webClient;

    // The base URL of our local Ollama container (e.g. http://ollama:11434)
    private final String ollamaBaseUrl;

    // The local model installed in Ollama to use as fallback
    private final String fallbackModel;

    // Jackson ObjectMapper to parse and modify JSON
    private final ObjectMapper objectMapper;
    private final Counter fallbackCounter;

    public FallbackController(WebClient.Builder webClientBuilder,
                              ObjectMapper objectMapper,
                              MeterRegistry meterRegistry,
                              @Value("${llm.provider.edge.base-url}") String ollamaBaseUrl,
                              @Value("${llm.provider.edge.model:llama3}") String fallbackModel) {
        HttpClient httpClient = HttpClient.create().responseTimeout(Duration.ofSeconds(30));
        this.webClient = webClientBuilder
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
        this.objectMapper = objectMapper;
        this.fallbackCounter = Counter.builder("aegis.fallback.triggered")
                .description("Number of times the circuit breaker routed to the local edge fallback")
                .register(meterRegistry);
        this.ollamaBaseUrl = ollamaBaseUrl;
        this.fallbackModel = fallbackModel;
    }

    // This endpoint is called by the Circuit Breaker when upstream LLM fails
    @PostMapping(value = "/edge-fallback", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<String>> handleFallback(ServerWebExchange exchange, @RequestBody String requestBody) {

        boolean isInternalCircuitBreakerForward =
                exchange.getAttribute(ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR) != null
                        || exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR) != null;

        if (!isInternalCircuitBreakerForward) {
            return Mono.just(ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"error\": \"Direct access to internal fallback endpoint is forbidden.\"}"));
        }

        fallbackCounter.increment();
        log.warn("Upstream LLM unavailable. Circuit Breaker tripped; rerouting to local Ollama model: {}", fallbackModel);

        // Ollama does not know the cloud model name; replace it with the local model name.
        String modifiedBody = replaceModelName(requestBody, fallbackModel);
        String ollamaUrl = ollamaBaseUrl + "/v1/chat/completions";

        return webClient.post()
                .uri(ollamaUrl)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(modifiedBody)
                .retrieve()
                .bodyToMono(String.class)
                .map(body -> ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body))
                // If Ollama ALSO fails (e.g., not running, model not found), return 503 Service Unavailable
                .onErrorResume(error -> {
                    log.error("Edge model fallback also failed: {}", error.getMessage());
                    return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body("{\"error\": \"Both primary LLM and local edge model are currently unavailable. Please try again later.\"}"));
                });
    }

    /**
     * Parses the JSON request body and replaces the "model" field value with the given model name.
     */
    private String replaceModelName(String requestBody, String newModelName) {
        try {
            JsonNode root = objectMapper.readTree(requestBody);
            if (root instanceof ObjectNode objectNode) {
                objectNode.put("model", newModelName);
                return objectMapper.writeValueAsString(objectNode);
            }
        } catch (Exception e) {
            log.warn("Could not parse request body to replace model name: {}", e.getMessage());
        }
        return requestBody;
    }
}

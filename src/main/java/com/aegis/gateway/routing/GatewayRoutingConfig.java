package com.aegis.gateway.routing;

import com.aegis.gateway.cache.SemanticCacheService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.buffer.DataBuffer;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Set;

// @Configuration tells Spring that this class contains setup instructions for the application.
@Configuration
public class GatewayRoutingConfig {

    private static final Logger log = LoggerFactory.getLogger(GatewayRoutingConfig.class);

    private final SemanticCacheService cacheService;
    private final ObjectMapper objectMapper;

    @Value("${llm.provider.openai.key:dummy-key}")
    private String upstreamApiKey;

    public GatewayRoutingConfig(SemanticCacheService cacheService, ObjectMapper objectMapper) {
        this.cacheService = cacheService;
        this.objectMapper = objectMapper;
    }

    // @Bean tells Spring to run this method on startup and save the resulting RouteLocator
    @Bean
    public RouteLocator customRouteLocator(RouteLocatorBuilder builder) {
        return builder.routes()
                .route("gemini_chat_route", r -> r
                        // 1. MATCH: Intercept requests coming to our Gateway at this path
                        .path("/api/v1/chat/completions")
                        // Cache the body in memory so it can be read by both upstream AND the FallbackController
                        .and().readBody(String.class, s -> true)

                        // 2. MODIFY: Transform the request before sending it to the Cloud LLM (Groq)
                        .filters(f -> f
                                // a. Rewrite /api/v1/chat/completions -> /openai/v1/chat/completions
                                .rewritePath("/api/v1/(?<segment>.*)", "/openai/v1/${segment}")

                                // b. Strip the tenant's internal Bearer token — we must NOT forward it to Groq.
                                .removeRequestHeader("Authorization")

                                // c. Inject our real Groq API key.
                                .addRequestHeader("Authorization", "Bearer " + upstreamApiKey)

                                // d. CRITICAL: Override the Host header to match Groq's domain.
                                .removeRequestHeader("Host")
                                .addRequestHeader("Host", "api.groq.com")

                                // Prevent upstream from compressing the response, because modifyResponseBody
                                // cannot easily parse gzipped/brotli streams back into Strings.
                                .removeRequestHeader("Accept-Encoding")

                                // e. Remove Expect: 100-continue header that some HTTP clients send.
                                .removeRequestHeader("Expect")

                                // f. Circuit Breaker — if upstream responds with a 5xx server error or times out,
                                //    automatically reroute to our local Ollama fallback.
                                .circuitBreaker(config -> config
                                        .setName("openaiCircuitBreaker")
                                        .setFallbackUri("forward:/edge-fallback")
                                        .setStatusCodes(Set.of("500", "502", "503", "504"))
                                )

                                // g. Cache the response! Intercept the response before it reaches the user.
                                .modifyResponseBody(String.class, String.class, (exchange, responseBody) -> {
                                    var statusCode = exchange.getResponse().getStatusCode();
                                    if (responseBody != null && statusCode != null && statusCode.is2xxSuccessful()) {
                                        Object cachedBody = exchange.getAttribute(ServerWebExchangeUtils.CACHED_REQUEST_BODY_ATTR);
                                        String requestBody = null;
                                        if (cachedBody instanceof String str) {
                                            requestBody = str;
                                        } else if (cachedBody instanceof DataBuffer buffer) {
                                            requestBody = buffer.toString(StandardCharsets.UTF_8);
                                        }

                                        if (requestBody != null && !cacheService.isStreamingRequest(requestBody)) {
                                            try {
                                                String prompt = cacheService.extractPromptContext(requestBody);
                                                if (prompt != null) {
                                                    JsonNode responseRoot = objectMapper.readTree(responseBody);
                                                    JsonNode responseChoices = responseRoot.path("choices");

                                                    if (responseChoices.isArray() && !responseChoices.isEmpty()) {
                                                        String answerText = responseChoices.get(0).path("message").path("content").asText();
                                                        String tenantId = exchange.getRequest().getHeaders().getFirst("X-Tenant-ID");
                                                        if (tenantId != null && answerText != null && !answerText.isEmpty()) {
                                                            log.debug("Saving new AI text response to Semantic Cache asynchronously...");
                                                            cacheService.saveToCache(tenantId, prompt, answerText);
                                                        }
                                                    }
                                                }
                                            } catch (Exception e) {
                                                log.warn("Could not save to cache: {}", e.getMessage());
                                            }
                                        }
                                    }
                                    return Mono.justOrEmpty(responseBody);
                                })
                        )

                        // 3. DESTINATION: Forward the rewritten request to Groq's API servers.
                        .uri("https://api.groq.com")
                )
                .build();
    }
}

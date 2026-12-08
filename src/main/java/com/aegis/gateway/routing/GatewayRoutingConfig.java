package com.aegis.gateway.routing;

import com.aegis.gateway.cache.SemanticCacheService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Set;

@Configuration
public class GatewayRoutingConfig {

    private static final Logger log = LoggerFactory.getLogger(GatewayRoutingConfig.class);

    private final SemanticCacheService cacheService;
    private final ObjectMapper objectMapper;
    private final ProviderResolutionService providerResolutionService;
    private final ProviderAdapterRegistry adapterRegistry;

    public GatewayRoutingConfig(SemanticCacheService cacheService,
                                ObjectMapper objectMapper,
                                ProviderResolutionService providerResolutionService,
                                ProviderAdapterRegistry adapterRegistry) {
        this.cacheService = cacheService;
        this.objectMapper = objectMapper;
        this.providerResolutionService = providerResolutionService;
        this.adapterRegistry = adapterRegistry;
    }

    @Bean
    public RouteLocator customRouteLocator(RouteLocatorBuilder builder) {
        return builder.routes()
                .route("dynamic_llm_chat_route", r -> r
                        .path("/api/v1/chat/completions")
                        .and().readBody(String.class, s -> true)
                        .filters(f -> f
                                // 1. Resolve target LLM provider & model, and apply provider-specific headers
                                .filter((exchange, chain) -> {
                                    String requestBody = extractCachedBody(exchange);
                                    String tenantId = exchange.getRequest().getHeaders().getFirst("X-Tenant-ID");
                                    ResolvedProvider resolved;
                                    try {
                                        resolved = providerResolutionService.resolve(
                                                tenantId, exchange.getRequest().getHeaders(), requestBody
                                        );
                                    } catch (ProviderResolutionException ex) {
                                        exchange.getResponse().setStatusCode(ex.getStatus());
                                        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
                                        String errJson = "{\"error\":\"" + escapeJson(ex.getMessage()) + "\"}";
                                        DataBuffer buf = exchange.getResponse().bufferFactory()
                                                .wrap(errJson.getBytes(StandardCharsets.UTF_8));
                                        return exchange.getResponse().writeWith(Mono.just(buf));
                                    }

                                    exchange.getAttributes().put(ProviderResolutionService.ATTR_RESOLVED_PROVIDER, resolved);
                                    ProviderAdapter adapter = adapterRegistry.getAdapter(resolved.providerType());

                                    var mutatedRequest = exchange.getRequest().mutate()
                                            .headers(headers -> {
                                                headers.remove("Authorization");
                                                headers.remove(ProviderResolutionService.HEADER_UPSTREAM_KEY);
                                                headers.remove(ProviderResolutionService.HEADER_PROVIDER);
                                                headers.remove(ProviderResolutionService.HEADER_BASE_URL);
                                                headers.remove("Accept-Encoding");
                                                headers.remove("Expect");
                                                headers.remove("Host");
                                                headers.set("Host", resolved.fullChatUri().getAuthority());
                                                adapter.applyAuthHeaders(headers, resolved);
                                            })
                                            .build();

                                    return chain.filter(exchange.mutate().request(mutatedRequest).build());
                                })

                                // 2. Adapt request payload to the resolved provider's wire format
                                .modifyRequestBody(String.class, String.class, (exchange, body) -> {
                                    ResolvedProvider resolved = exchange.getAttribute(ProviderResolutionService.ATTR_RESOLVED_PROVIDER);
                                    if (resolved == null || body == null) {
                                        return Mono.justOrEmpty(body);
                                    }
                                    ProviderAdapter adapter = adapterRegistry.getAdapter(resolved.providerType());
                                    return Mono.just(adapter.adaptRequest(body, resolved));
                                })

                                // 3. Circuit Breaker — reroute to configurable fallback on 5xx / timeout
                                .circuitBreaker(config -> config
                                        .setName("openaiCircuitBreaker")
                                        .setFallbackUri("forward:/edge-fallback")
                                        .setStatusCodes(Set.of("500", "502", "503", "504"))
                                )

                                // 4. Adapt upstream response back to OpenAI format and save to semantic cache
                                .modifyResponseBody(String.class, String.class, (exchange, responseBody) -> {
                                    ResolvedProvider resolved = exchange.getAttribute(ProviderResolutionService.ATTR_RESOLVED_PROVIDER);
                                    String normalizedResponse = responseBody;
                                    if (resolved != null && responseBody != null) {
                                        ProviderAdapter adapter = adapterRegistry.getAdapter(resolved.providerType());
                                        normalizedResponse = adapter.adaptResponse(responseBody, resolved);
                                    }

                                    var statusCode = exchange.getResponse().getStatusCode();
                                    if (normalizedResponse != null && statusCode != null && statusCode.is2xxSuccessful()) {
                                        String requestBody = extractCachedBody(exchange);
                                        if (requestBody != null && !cacheService.isStreamingRequest(requestBody)) {
                                            try {
                                                String prompt = cacheService.extractPromptContext(requestBody);
                                                if (prompt != null) {
                                                    JsonNode responseRoot = objectMapper.readTree(normalizedResponse);
                                                    JsonNode responseChoices = responseRoot.path("choices");

                                                    if (responseChoices.isArray() && !responseChoices.isEmpty()) {
                                                        String answerText = responseChoices.get(0).path("message").path("content").asText();
                                                        String tenantId = exchange.getRequest().getHeaders().getFirst("X-Tenant-ID");
                                                        if (tenantId != null && answerText != null && !answerText.isEmpty()) {
                                                            String model = cacheService.extractModel(requestBody);
                                                            String providerName = resolved != null ? resolved.providerName() : "default";
                                                            log.debug("Saving new AI text response to Semantic Cache asynchronously...");
                                                            cacheService.saveToCache(tenantId, model, providerName, prompt, answerText);
                                                        }
                                                    }
                                                }
                                            } catch (Exception e) {
                                                log.warn("Could not save to cache: {}", e.getMessage());
                                            }
                                        }
                                    }
                                    return Mono.justOrEmpty(normalizedResponse);
                                })
                        )
                        // Placeholder URI; DynamicRouteUrlFilter overrides GATEWAY_REQUEST_URL_ATTR per request
                        .uri("https://api.groq.com")
                )
                .build();
    }

    private static String extractCachedBody(ServerWebExchange exchange) {
        Object cachedBody = exchange.getAttribute(ServerWebExchangeUtils.CACHED_REQUEST_BODY_ATTR);
        if (cachedBody instanceof String str) {
            return str;
        }
        if (cachedBody instanceof DataBuffer buffer) {
            return buffer.toString(StandardCharsets.UTF_8);
        }
        return null;
    }

    private static String escapeJson(String input) {
        if (input == null) {
            return "";
        }
        return input.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}

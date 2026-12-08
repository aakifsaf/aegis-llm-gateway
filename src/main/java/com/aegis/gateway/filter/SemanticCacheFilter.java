package com.aegis.gateway.filter;

import com.aegis.gateway.cache.SemanticCacheService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Component
public class SemanticCacheFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(SemanticCacheFilter.class);

    private final SemanticCacheService cacheService;
    private final ObjectMapper objectMapper;
    private final Counter cacheHitCounter;
    private final Counter cacheMissCounter;

    public SemanticCacheFilter(SemanticCacheService cacheService,
                               ObjectMapper objectMapper,
                               MeterRegistry meterRegistry) {
        this.cacheService = cacheService;
        this.objectMapper = objectMapper;
        this.cacheHitCounter = Counter.builder("aegis.cache.hit")
                .description("Number of semantic cache hits")
                .register(meterRegistry);
        this.cacheMissCounter = Counter.builder("aegis.cache.miss")
                .description("Number of semantic cache misses")
                .register(meterRegistry);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {

        Object cachedBody = exchange.getAttribute(ServerWebExchangeUtils.CACHED_REQUEST_BODY_ATTR);
        String requestBody = null;

        if (cachedBody instanceof String str) {
            requestBody = str;
        } else if (cachedBody instanceof DataBuffer buffer) {
            requestBody = buffer.toString(StandardCharsets.UTF_8);
        }

        if (requestBody != null && !requestBody.isEmpty() && !cacheService.isStreamingRequest(requestBody)) {
            String tenantId = exchange.getRequest().getHeaders().getFirst("X-Tenant-ID");
            String prompt = cacheService.extractPromptContext(requestBody);
            String model = cacheService.extractModel(requestBody);

            if (tenantId != null && prompt != null) {
                log.debug("Checking semantic cache for tenant {} (model={})...", tenantId, model);

                return cacheService.checkCache(tenantId, model, prompt)
                        .flatMap(cachedContent -> {
                            cacheHitCounter.increment();
                            log.info("Semantic Cache HIT! Returning synthesized JSON response.");
                            String dynamicResponse = buildCachedJsonResponse(cachedContent);
                            return writeResponse(exchange, dynamicResponse);
                        })
                        .switchIfEmpty(Mono.defer(() -> {
                            cacheMissCounter.increment();
                            log.debug("Semantic Cache MISS. Forwarding to AI model...");
                            return chain.filter(exchange);
                        }));
            }
        }

        return chain.filter(exchange);
    }

    private String buildCachedJsonResponse(String answerText) {
        try {
            ObjectNode root = objectMapper.createObjectNode();
            root.put("id", "chatcmpl-" + UUID.randomUUID().toString().substring(0, 8));
            root.put("object", "chat.completion");
            root.put("created", System.currentTimeMillis() / 1000);
            root.put("model", "semantic-cache");

            ArrayNode choices = root.putArray("choices");
            ObjectNode choice = choices.addObject();
            choice.put("index", 0);

            ObjectNode message = choice.putObject("message");
            message.put("role", "assistant");
            message.put("content", answerText);

            choice.put("finish_reason", "stop");

            ObjectNode usage = root.putObject("usage");
            usage.put("prompt_tokens", 0);
            usage.put("completion_tokens", 0);
            usage.put("total_tokens", 0);

            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            log.error("Failed to format cached JSON response: {}", e.getMessage());
            return "{\"error\": \"Cache formatting failed\"}";
        }
    }

    private Mono<Void> writeResponse(ServerWebExchange exchange, String responseBody) {
        exchange.getResponse().setStatusCode(HttpStatus.OK);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        exchange.getResponse().getHeaders().add("X-Cache-Status", "HIT");

        DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(responseBody.getBytes(StandardCharsets.UTF_8));
        return exchange.getResponse().writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        return 0; // Run after AuthFilter
    }
}

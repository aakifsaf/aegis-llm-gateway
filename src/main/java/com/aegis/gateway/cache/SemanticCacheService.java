package com.aegis.gateway.cache;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

// @Service tells Spring this class contains business logic
@Service
public class SemanticCacheService {

    private static final Logger log = LoggerFactory.getLogger(SemanticCacheService.class);
    private static final double COHERE_RELEVANCE_THRESHOLD = 0.85;

    private final VectorStore vectorStore;
    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final Counter vetoCounter;
    private final String cohereApiKey;
    private final long cacheTtlHours;

    // Spring automatically injects the pgvector store we configured in application.yml
    public SemanticCacheService(VectorStore vectorStore,
                                WebClient.Builder webClientBuilder,
                                ObjectMapper objectMapper,
                                JdbcTemplate jdbcTemplate,
                                MeterRegistry meterRegistry,
                                @Value("${llm.provider.cohere.key}") String cohereApiKey,
                                @Value("${aegis.cache.ttl-hours:24}") long cacheTtlHours) {
        this.vectorStore = vectorStore;
        this.cohereApiKey = cohereApiKey;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.cacheTtlHours = cacheTtlHours;
        this.vetoCounter = Counter.builder("aegis.cache.veto")
                .description("Number of vector matches vetoed by Cohere Rerank intent validation")
                .register(meterRegistry);
        HttpClient httpClient = HttpClient.create().responseTimeout(Duration.ofSeconds(3));
        this.webClient = webClientBuilder
                .baseUrl("https://api.cohere.com")
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }

    /**
     * Checks if a semantically similar prompt has been asked recently by the same tenant, and validates intent.
     * @param tenantId The authenticated tenant's ID for strict cache isolation
     * @param prompt The user's question (e.g., "What is Java?")
     * @return A Mono containing the cached response text, or empty if no valid match is found
     */
    public Mono<String> checkCache(String tenantId, String prompt) {
        return checkCache(tenantId, null, prompt);
    }

    /**
     * Checks if a semantically similar prompt has been asked recently by the same tenant and model.
     */
    public Mono<String> checkCache(String tenantId, String model, String prompt) {
        if (tenantId == null || tenantId.isBlank()) {
            return Mono.empty();
        }
        return Mono.fromCallable(() -> {
            FilterExpressionBuilder b = new FilterExpressionBuilder();
            var filterExpr = (model != null && !model.isBlank())
                    ? b.and(b.eq("tenant_id", tenantId), b.eq("model", model)).build()
                    : b.eq("tenant_id", tenantId).build();
            return vectorStore.similaritySearch(
                    SearchRequest.query(prompt)
                            .withTopK(1)
                            .withSimilarityThreshold(0.85f)
                            .withFilterExpression(filterExpr)
            );
        })
        .subscribeOn(Schedulers.boundedElastic())
        .flatMap(results -> {
            if (results == null || results.isEmpty()) {
                return Mono.empty();
            }

            Document match = results.get(0);
            String cachedPrompt = match.getContent();
            String cachedResponse = (String) match.getMetadata().get("cached_response");
            if (cachedResponse == null || cachedResponse.isEmpty()) {
                return Mono.empty();
            }

            log.debug("Concept match found in DB. Distance: {}", match.getMetadata().get("distance"));
            log.debug("Verifying deep intent with Cohere Rerank API...");

            String requestBody;
            try {
                requestBody = objectMapper.writeValueAsString(Map.of(
                        "model", "rerank-english-v3.0",
                        "query", prompt,
                        "documents", List.of(cachedPrompt),
                        "top_n", 1
                ));
            } catch (Exception e) {
                log.warn("Failed to serialize Cohere request body: {}", e.getMessage());
                return Mono.empty();
            }

            return webClient.post()
                    .uri("/v1/rerank")
                    .header("Authorization", "Bearer " + cohereApiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToMono(String.class)
                    .flatMap(response -> {
                        try {
                            JsonNode root = objectMapper.readTree(response);
                            JsonNode resultsNode = root.path("results");
                            if (!resultsNode.isArray() || resultsNode.isEmpty()) {
                                log.warn("Cohere returned empty results array");
                                return Mono.empty();
                            }
                            double relevanceScore = resultsNode.get(0).path("relevance_score").asDouble();
                            log.debug("Cohere relevance score: {}", relevanceScore);

                            if (relevanceScore > COHERE_RELEVANCE_THRESHOLD) {
                                log.debug("Cohere logic check PASSED. Returning cache hit.");
                                return Mono.just(cachedResponse);
                            } else {
                                vetoCounter.increment();
                                log.debug("Cohere logic check FAILED (score={}). Vetoing cache hit.", relevanceScore);
                                return Mono.empty();
                            }
                        } catch (Exception e) {
                            log.warn("Cohere response parsing error: {}", e.getMessage());
                            return Mono.empty();
                        }
                    })
                    .onErrorResume(e -> {
                        log.warn("Cohere Rerank API call failed, falling back to cache MISS: {}", e.getMessage());
                        return Mono.empty();
                    });
        })
        .onErrorResume(e -> {
            log.warn("Vector search failed, falling back to cache MISS: {}", e.getMessage());
            return Mono.empty();
        });
    }

    /**
     * Extracts a normalized prompt context string from an OpenAI-compatible chat request JSON.
     * Returns null if the JSON is invalid or has no messages.
     */
    public String extractPromptContext(String requestJson) {
        if (requestJson == null || requestJson.isEmpty()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(requestJson);
            JsonNode messages = root.path("messages");
            if (!messages.isArray() || messages.isEmpty()) {
                return null;
            }
            StringBuilder fullContext = new StringBuilder();
            String model = root.path("model").asText("");
            if (!model.isEmpty()) {
                fullContext.append("model: ").append(model).append("\n");
            }
            for (JsonNode message : messages) {
                String role = message.path("role").asText();
                JsonNode contentNode = message.path("content");
                String content = contentNode.isTextual() ? contentNode.asText() : contentNode.toString();
                fullContext.append(role).append(": ").append(content).append("\n");
            }
            return fullContext.toString().trim();
        } catch (Exception e) {
            log.debug("Failed to parse request JSON for prompt extraction: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Extracts the "model" field from an OpenAI-compatible chat request JSON, or null if absent.
     */
    public String extractModel(String requestJson) {
        if (requestJson == null || requestJson.isEmpty()) {
            return null;
        }
        try {
            String model = objectMapper.readTree(requestJson).path("model").asText("");
            return model.isBlank() ? null : model;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Returns true if the request explicitly enables SSE streaming ("stream": true).
     */
    public boolean isStreamingRequest(String requestJson) {
        if (requestJson == null || requestJson.isEmpty()) {
            return false;
        }
        try {
            return objectMapper.readTree(requestJson).path("stream").asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Saves a new prompt and its response into the vector database asynchronously, scoped to a tenant.
     */
    public void saveToCache(String tenantId, String prompt, String jsonResponse) {
        saveToCache(tenantId, null, null, prompt, jsonResponse);
    }

    /**
     * Saves a new prompt and its response into the vector database asynchronously, scoped to tenant and model.
     */
    public void saveToCache(String tenantId, String model, String provider, String prompt, String jsonResponse) {
        if (tenantId == null || tenantId.isBlank()) {
            return;
        }
        Mono.fromRunnable(() -> {
            var metadata = new java.util.HashMap<String, Object>();
            metadata.put("cached_response", jsonResponse);
            metadata.put("tenant_id", tenantId);
            metadata.put("created_at", Instant.now().getEpochSecond());
            if (model != null && !model.isBlank()) {
                metadata.put("model", model);
            }
            if (provider != null && !provider.isBlank()) {
                metadata.put("provider", provider);
            }
            Document doc = new Document(prompt, metadata);
            vectorStore.add(List.of(doc));
        })
        .subscribeOn(Schedulers.boundedElastic())
        .doOnError(e -> log.warn("Failed to save response to semantic cache: {}", e.getMessage()))
        .onErrorComplete()
        .subscribe();
    }

    /**
     * Periodically purges expired semantic cache entries older than aegis.cache.ttl-hours.
     */
    @Scheduled(fixedDelayString = "${aegis.cache.cleanup-interval-ms:3600000}")
    public void cleanupExpiredCacheEntries() {
        long cutoffEpoch = Instant.now().minus(Duration.ofHours(cacheTtlHours)).getEpochSecond();
        try {
            int deleted = jdbcTemplate.update(
                    "DELETE FROM vector_store WHERE (metadata->>'created_at') IS NOT NULL AND (metadata->>'created_at')::bigint < ?",
                    cutoffEpoch
            );
            if (deleted > 0) {
                log.info("Purged {} expired semantic cache entries older than {} hours", deleted, cacheTtlHours);
            }
        } catch (Exception e) {
            log.debug("Skipping semantic cache TTL cleanup: {}", e.getMessage());
        }
    }
}

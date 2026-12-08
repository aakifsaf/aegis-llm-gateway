package com.aegis.gateway.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SemanticCacheServiceTest {

    @Mock
    private VectorStore vectorStore;

    @Mock
    private JdbcTemplate jdbcTemplate;

    private SemanticCacheService service;

    @BeforeEach
    void setUp() {
        service = new SemanticCacheService(
                vectorStore,
                WebClient.builder(),
                new ObjectMapper(),
                jdbcTemplate,
                new SimpleMeterRegistry(),
                "test-cohere-key",
                24L
        );
    }

    @Test
    void extractsModelAndMessagesFromChatRequest() {
        String json = """
                {
                  "model": "openai/gpt-oss-20b",
                  "stream": false,
                  "messages": [
                    {"role": "system", "content": "Be concise."},
                    {"role": "user", "content": "How to fix OOM?"}
                  ]
                }
                """;

        assertThat(service.isStreamingRequest(json)).isFalse();
        assertThat(service.extractPromptContext(json)).isEqualTo(
                "model: openai/gpt-oss-20b\nsystem: Be concise.\nuser: How to fix OOM?"
        );
    }

    @Test
    void detectsStreamingRequest() {
        String json = "{\"model\": \"gpt-oss-20b\", \"stream\": true, \"messages\": []}";
        assertThat(service.isStreamingRequest(json)).isTrue();
    }

    @Test
    void checkCacheReturnsEmptyWhenNoTenantOrNoMatch() {
        assertThat(service.checkCache("", "hello").blockOptional()).isEmpty();

        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(Collections.emptyList());
        assertThat(service.checkCache("tenant-1", "hello").blockOptional()).isEmpty();
        assertThat(service.checkCache("tenant-1", "gpt-4o", "hello").blockOptional()).isEmpty();
    }

    @Test
    void modelScopedSearchAppliesModelFilterExpression() {
        org.mockito.ArgumentCaptor<SearchRequest> captor = org.mockito.ArgumentCaptor.forClass(SearchRequest.class);
        when(vectorStore.similaritySearch(captor.capture())).thenReturn(Collections.emptyList());

        service.checkCache("tenant-1", "gpt-4o", "hello").blockOptional();

        SearchRequest captured = captor.getValue();
        assertThat(captured.getFilterExpression()).isNotNull();
        assertThat(captured.getFilterExpression().toString()).contains("model");
    }
}

package com.aegis.gateway.routing;

import com.aegis.gateway.model.ProviderType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/**
 * Adapter for OpenAI-compatible APIs (OpenAI, Groq, Together, OpenRouter, DeepSeek, Ollama, vLLM, Gemini OpenAI endpoint).
 */
@Component
public class OpenAiCompatibleAdapter implements ProviderAdapter {

    private final ObjectMapper objectMapper;

    public OpenAiCompatibleAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean supports(ProviderType type) {
        return type == ProviderType.OPENAI_COMPATIBLE || type == ProviderType.OLLAMA;
    }

    @Override
    public String adaptRequest(String openAiRequestJson, ResolvedProvider provider) {
        if (openAiRequestJson == null || openAiRequestJson.isBlank()
                || provider.requestedModel() == null || provider.requestedModel().isBlank()) {
            return openAiRequestJson;
        }
        try {
            JsonNode root = objectMapper.readTree(openAiRequestJson);
            if (root instanceof ObjectNode objectNode) {
                String currentModel = objectNode.path("model").asText("");
                if (!provider.requestedModel().equals(currentModel)) {
                    objectNode.put("model", provider.requestedModel());
                    return objectMapper.writeValueAsString(objectNode);
                }
            }
        } catch (Exception ignored) {
            // Fall through with original JSON if not modifiable
        }
        return openAiRequestJson;
    }

    @Override
    public String adaptResponse(String providerResponseJson, ResolvedProvider provider) {
        return providerResponseJson;
    }

    @Override
    public void applyAuthHeaders(HttpHeaders headers, ResolvedProvider provider) {
        if (provider.apiKey() != null && !provider.apiKey().isBlank()) {
            String headerName = (provider.authHeaderName() != null && !provider.authHeaderName().isBlank())
                    ? provider.authHeaderName()
                    : HttpHeaders.AUTHORIZATION;
            String prefix = provider.authPrefix() != null ? provider.authPrefix() : "Bearer ";
            headers.set(headerName, prefix + provider.apiKey());
        }
    }
}

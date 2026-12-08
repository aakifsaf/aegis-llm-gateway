package com.aegis.gateway.routing;

import com.aegis.gateway.model.ProviderType;
import org.springframework.http.HttpHeaders;

/**
 * Adapts OpenAI-compatible chat completion requests/responses to and from a specific provider protocol.
 */
public interface ProviderAdapter {

    boolean supports(ProviderType type);

    String adaptRequest(String openAiRequestJson, ResolvedProvider provider);

    String adaptResponse(String providerResponseJson, ResolvedProvider provider);

    void applyAuthHeaders(HttpHeaders headers, ResolvedProvider provider);
}

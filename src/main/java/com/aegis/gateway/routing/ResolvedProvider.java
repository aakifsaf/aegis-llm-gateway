package com.aegis.gateway.routing;

import com.aegis.gateway.model.ProviderType;

import java.net.URI;

/**
 * Fully resolved upstream provider configuration and effective model for a single request.
 */
public record ResolvedProvider(
        String providerName,
        ProviderType providerType,
        String baseUrl,
        String chatPath,
        String apiKey,
        String authHeaderName,
        String authPrefix,
        String requestedModel,
        String fallbackProviderName,
        String fallbackModel
) {
    public URI fullChatUri() {
        String normalizedBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String path = (chatPath == null || chatPath.isBlank()) ? defaultPathFor(providerType) : chatPath;
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        return URI.create(normalizedBase + path);
    }

    public static String defaultPathFor(ProviderType type) {
        if (type == ProviderType.ANTHROPIC) {
            return "/v1/messages";
        }
        return "/v1/chat/completions";
    }
}

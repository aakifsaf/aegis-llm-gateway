package com.aegis.gateway.routing;

import com.aegis.gateway.model.LlmProvider;
import com.aegis.gateway.model.ProviderType;
import com.aegis.gateway.repository.LlmProviderRepository;
import com.aegis.gateway.security.ApiKeyEncryptionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Resolves the target upstream LLM provider and model for an incoming gateway request.
 */
@Service
public class ProviderResolutionService {

    public static final String HEADER_PROVIDER = "X-LLM-Provider";
    public static final String HEADER_BASE_URL = "X-LLM-Base-URL";
    public static final String HEADER_UPSTREAM_KEY = "X-Upstream-Api-Key";
    public static final String ATTR_RESOLVED_PROVIDER = "AEGIS_RESOLVED_PROVIDER";

    private final LlmProviderRepository providerRepository;
    private final ApiKeyEncryptionService encryptionService;
    private final ObjectMapper objectMapper;
    private final String defaultBaseUrl;
    private final String defaultChatPath;
    private final String defaultApiKey;
    private final boolean allowAdhocBaseUrl;

    public ProviderResolutionService(
            LlmProviderRepository providerRepository,
            ApiKeyEncryptionService encryptionService,
            ObjectMapper objectMapper,
            @Value("${llm.provider.default.base-url:https://api.groq.com/openai}") String defaultBaseUrl,
            @Value("${llm.provider.default.chat-path:/v1/chat/completions}") String defaultChatPath,
            @Value("${llm.provider.openai.key:}") String defaultApiKey,
            @Value("${aegis.routing.allow-adhoc-base-url:true}") boolean allowAdhocBaseUrl) {
        this.providerRepository = providerRepository;
        this.encryptionService = encryptionService;
        this.objectMapper = objectMapper;
        this.defaultBaseUrl = defaultBaseUrl;
        this.defaultChatPath = defaultChatPath;
        this.defaultApiKey = defaultApiKey;
        this.allowAdhocBaseUrl = allowAdhocBaseUrl;
    }

    public ResolvedProvider resolve(String tenantIdHeader, HttpHeaders headers, String requestBody) {
        UUID tenantId = parseTenantId(tenantIdHeader);
        String rawModel = extractModel(requestBody);
        String adhocBaseUrl = headers.getFirst(HEADER_BASE_URL);
        String explicitProvider = headers.getFirst(HEADER_PROVIDER);
        String overrideApiKey = headers.getFirst(HEADER_UPSTREAM_KEY);

        // 1. Ad-hoc OpenAI-compatible endpoint via X-LLM-Base-URL header
        if (adhocBaseUrl != null && !adhocBaseUrl.isBlank()) {
            if (!allowAdhocBaseUrl) {
                throw new ProviderResolutionException(HttpStatus.FORBIDDEN, "Ad-hoc base URL routing is disabled.");
            }
            validateHttpUri(adhocBaseUrl);
            return new ResolvedProvider(
                    "adhoc",
                    ProviderType.OPENAI_COMPATIBLE,
                    adhocBaseUrl.trim(),
                    "/v1/chat/completions",
                    overrideApiKey != null ? overrideApiKey : "",
                    "Authorization",
                    "Bearer ",
                    rawModel,
                    null,
                    null
            );
        }

        // 2. Explicit X-LLM-Provider header
        if (explicitProvider != null && !explicitProvider.isBlank()) {
            LlmProvider provider = findProviderByName(tenantId, explicitProvider.trim())
                    .orElseThrow(() -> new ProviderResolutionException(
                            HttpStatus.BAD_REQUEST,
                            "Unknown or disabled LLM provider: " + explicitProvider
                    ));
            return toResolvedProvider(provider, rawModel, overrideApiKey);
        }

        // 3. Model-prefix routing (e.g. "anthropic/claude-3-5-sonnet" or "openai/gpt-4o")
        if (rawModel != null && rawModel.contains("/")) {
            int slashIdx = rawModel.indexOf('/');
            String prefix = rawModel.substring(0, slashIdx).trim();
            String strippedModel = rawModel.substring(slashIdx + 1).trim();
            if (!prefix.isEmpty() && !strippedModel.isEmpty()) {
                Optional<LlmProvider> prefixedProvider = findProviderByName(tenantId, prefix);
                if (prefixedProvider.isPresent()) {
                    return toResolvedProvider(prefixedProvider.get(), strippedModel, overrideApiKey);
                }
            }
        }

        // 4. Tenant default -> Global default -> application.yml default
        Optional<LlmProvider> defaultProvider = findDefaultProvider(tenantId);
        if (defaultProvider.isPresent()) {
            return toResolvedProvider(defaultProvider.get(), rawModel, overrideApiKey);
        }

        return new ResolvedProvider(
                "default",
                ProviderType.OPENAI_COMPATIBLE,
                defaultBaseUrl,
                defaultChatPath,
                overrideApiKey != null && !overrideApiKey.isBlank() ? overrideApiKey : defaultApiKey,
                "Authorization",
                "Bearer ",
                rawModel,
                null,
                null
        );
    }

    public Optional<LlmProvider> findProviderByName(UUID tenantId, String name) {
        if (tenantId != null) {
            Optional<LlmProvider> tenantScoped = providerRepository.findByTenantIdAndNameIgnoreCase(tenantId, name)
                    .filter(LlmProvider::isEnabled);
            if (tenantScoped.isPresent()) {
                return tenantScoped;
            }
        }
        return providerRepository.findByTenantIdIsNullAndNameIgnoreCase(name)
                .filter(LlmProvider::isEnabled);
    }

    public List<LlmProvider> listAvailableProviders(UUID tenantId) {
        List<LlmProvider> globals = providerRepository.findByTenantIdIsNullAndEnabledTrue();
        if (tenantId == null) {
            return globals;
        }
        List<LlmProvider> tenantProviders = providerRepository.findByTenantIdAndEnabledTrue(tenantId);
        Set<String> tenantNames = tenantProviders.stream()
                .map(p -> p.getName().toLowerCase())
                .collect(Collectors.toSet());
        List<LlmProvider> combined = new java.util.ArrayList<>(tenantProviders);
        for (LlmProvider global : globals) {
            if (!tenantNames.contains(global.getName().toLowerCase())) {
                combined.add(global);
            }
        }
        return combined;
    }

    private Optional<LlmProvider> findDefaultProvider(UUID tenantId) {
        if (tenantId != null) {
            Optional<LlmProvider> tenantDefault = providerRepository.findByTenantIdAndEnabledTrue(tenantId)
                    .stream()
                    .filter(LlmProvider::isDefault)
                    .findFirst();
            if (tenantDefault.isPresent()) {
                return tenantDefault;
            }
        }
        return providerRepository.findByTenantIdIsNullAndEnabledTrue()
                .stream()
                .filter(LlmProvider::isDefault)
                .findFirst();
    }

    private ResolvedProvider toResolvedProvider(LlmProvider provider, String requestedModel, String overrideApiKey) {
        String effectiveModel = (requestedModel == null || requestedModel.isBlank())
                ? provider.getDefaultModel()
                : requestedModel;

        validateAllowedModel(provider, effectiveModel);

        String apiKey = (overrideApiKey != null && !overrideApiKey.isBlank())
                ? overrideApiKey
                : encryptionService.decrypt(provider.getEncryptedApiKey());

        String authHeader = (provider.getAuthHeaderName() != null && !provider.getAuthHeaderName().isBlank())
                ? provider.getAuthHeaderName()
                : (provider.getProviderType() == ProviderType.ANTHROPIC ? "x-api-key" : "Authorization");

        String authPrefix = provider.getAuthPrefix() != null
                ? provider.getAuthPrefix()
                : (provider.getProviderType() == ProviderType.ANTHROPIC ? "" : "Bearer ");

        return new ResolvedProvider(
                provider.getName(),
                provider.getProviderType(),
                provider.getBaseUrl(),
                provider.getChatPath(),
                apiKey != null ? apiKey : "",
                authHeader,
                authPrefix,
                effectiveModel,
                provider.getFallbackProviderName(),
                provider.getFallbackModel()
        );
    }

    private void validateAllowedModel(LlmProvider provider, String effectiveModel) {
        String allowed = provider.getAllowedModels();
        if (allowed == null || allowed.isBlank() || "*".equals(allowed.trim())) {
            return;
        }
        if (effectiveModel == null || effectiveModel.isBlank()) {
            throw new ProviderResolutionException(
                    HttpStatus.BAD_REQUEST,
                    "A model must be specified for provider: " + provider.getName()
            );
        }
        Set<String> allowedSet = Arrays.stream(allowed.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
        if (!allowedSet.contains(effectiveModel)) {
            throw new ProviderResolutionException(
                    HttpStatus.BAD_REQUEST,
                    "Model '" + effectiveModel + "' is not allowed for provider '" + provider.getName() + "'"
            );
        }
    }

    private String extractModel(String requestBody) {
        if (requestBody == null || requestBody.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(requestBody);
            String model = root.path("model").asText(null);
            return (model != null && !model.isBlank()) ? model : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static UUID parseTenantId(String tenantIdHeader) {
        if (tenantIdHeader == null || tenantIdHeader.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(tenantIdHeader.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static void validateHttpUri(String rawUrl) {
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) || uri.getHost() == null) {
                throw new ProviderResolutionException(HttpStatus.BAD_REQUEST, "Invalid X-LLM-Base-URL: " + rawUrl);
            }
        } catch (IllegalArgumentException e) {
            throw new ProviderResolutionException(HttpStatus.BAD_REQUEST, "Invalid X-LLM-Base-URL: " + rawUrl);
        }
    }
}

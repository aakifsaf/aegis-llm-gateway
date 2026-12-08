package com.aegis.gateway.routing;

import com.aegis.gateway.model.LlmProvider;
import com.aegis.gateway.model.ProviderType;
import com.aegis.gateway.repository.LlmProviderRepository;
import com.aegis.gateway.security.ApiKeyEncryptionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.util.List;
import java.util.UUID;

/**
 * Self-service API for tenants to list, register, and delete their upstream LLM providers and models.
 */
@RestController
@RequestMapping("/api/v1/providers")
public class ProviderController {

    private final LlmProviderRepository providerRepository;
    private final ProviderResolutionService resolutionService;
    private final ApiKeyEncryptionService encryptionService;

    public ProviderController(LlmProviderRepository providerRepository,
                              ProviderResolutionService resolutionService,
                              ApiKeyEncryptionService encryptionService) {
        this.providerRepository = providerRepository;
        this.resolutionService = resolutionService;
        this.encryptionService = encryptionService;
    }

    @GetMapping
    public Mono<ResponseEntity<List<ProviderResponse>>> listProviders(
            @RequestHeader(value = "X-Tenant-ID", required = false) String tenantIdHeader) {
        UUID tenantId = parseTenantId(tenantIdHeader);
        if (tenantId == null) {
            return Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED).build());
        }
        return Mono.fromCallable(() -> resolutionService.listAvailableProviders(tenantId)
                        .stream()
                        .map(ProviderResponse::from)
                        .toList())
                .subscribeOn(Schedulers.boundedElastic())
                .map(ResponseEntity::ok);
    }

    @PostMapping
    public Mono<ResponseEntity<Object>> upsertProvider(
            @RequestHeader(value = "X-Tenant-ID", required = false) String tenantIdHeader,
            @RequestBody UpsertProviderRequest request) {
        UUID tenantId = parseTenantId(tenantIdHeader);
        if (tenantId == null) {
            return Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED).build());
        }
        if (request.name() == null || request.name().isBlank()
                || request.baseUrl() == null || request.baseUrl().isBlank()) {
            return Mono.just(ResponseEntity.badRequest().body("{\"error\":\"name and baseUrl are required\"}"));
        }
        if (!isValidHttpUrl(request.baseUrl())) {
            return Mono.just(ResponseEntity.badRequest().body("{\"error\":\"baseUrl must be a valid http/https URL\"}"));
        }

        return Mono.fromCallable(() -> {
            String normalizedName = request.name().trim().toLowerCase();
            LlmProvider provider = providerRepository.findByTenantIdAndNameIgnoreCase(tenantId, normalizedName)
                    .orElseGet(LlmProvider::new);
            boolean isNew = provider.getId() == null;

            if (request.isDefault()) {
                List<LlmProvider> existing = providerRepository.findByTenantIdAndEnabledTrue(tenantId);
                for (LlmProvider other : existing) {
                    if (other.isDefault() && !other.getName().equalsIgnoreCase(normalizedName)) {
                        other.setDefault(false);
                        providerRepository.save(other);
                    }
                }
            }

            provider.setTenantId(tenantId);
            provider.setName(normalizedName);
            provider.setProviderType(request.providerType() != null ? request.providerType() : ProviderType.OPENAI_COMPATIBLE);
            provider.setBaseUrl(request.baseUrl().trim());
            provider.setChatPath(request.chatPath());
            if (request.apiKey() != null && !request.apiKey().isBlank()) {
                provider.setEncryptedApiKey(encryptionService.encrypt(request.apiKey().trim()));
            }
            provider.setAuthHeaderName(request.authHeaderName());
            provider.setAuthPrefix(request.authPrefix());
            provider.setDefaultModel(request.defaultModel());
            provider.setAllowedModels(request.allowedModels());
            provider.setFallbackProviderName(request.fallbackProviderName());
            provider.setFallbackModel(request.fallbackModel());
            provider.setDefault(request.isDefault());
            provider.setEnabled(request.enabled() != null ? request.enabled() : true);

            LlmProvider saved = providerRepository.save(provider);
            return ResponseEntity.status(isNew ? HttpStatus.CREATED : HttpStatus.OK)
                    .<Object>body(ProviderResponse.from(saved));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @DeleteMapping("/{name}")
    public Mono<ResponseEntity<Void>> deleteProvider(
            @RequestHeader(value = "X-Tenant-ID", required = false) String tenantIdHeader,
            @PathVariable String name) {
        UUID tenantId = parseTenantId(tenantIdHeader);
        if (tenantId == null) {
            return Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED).build());
        }
        return Mono.fromCallable(() -> {
            var existing = providerRepository.findByTenantIdAndNameIgnoreCase(tenantId, name.trim());
            if (existing.isEmpty()) {
                return ResponseEntity.notFound().<Void>build();
            }
            providerRepository.delete(existing.get());
            return ResponseEntity.noContent().<Void>build();
        }).subscribeOn(Schedulers.boundedElastic());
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

    private static boolean isValidHttpUrl(String rawUrl) {
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            return scheme != null && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && uri.getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public record UpsertProviderRequest(
            String name,
            ProviderType providerType,
            String baseUrl,
            String chatPath,
            String apiKey,
            String authHeaderName,
            String authPrefix,
            String defaultModel,
            String allowedModels,
            String fallbackProviderName,
            String fallbackModel,
            boolean isDefault,
            Boolean enabled
    ) {}

    public record ProviderResponse(
            UUID id,
            String scope,
            String name,
            ProviderType providerType,
            String baseUrl,
            String chatPath,
            boolean hasApiKey,
            String defaultModel,
            String allowedModels,
            String fallbackProviderName,
            String fallbackModel,
            boolean isDefault,
            boolean enabled
    ) {
        public static ProviderResponse from(LlmProvider p) {
            return new ProviderResponse(
                    p.getId(),
                    p.getTenantId() == null ? "global" : "tenant",
                    p.getName(),
                    p.getProviderType(),
                    p.getBaseUrl(),
                    p.getChatPath() != null ? p.getChatPath() : ResolvedProvider.defaultPathFor(p.getProviderType()),
                    p.getEncryptedApiKey() != null && !p.getEncryptedApiKey().isBlank(),
                    p.getDefaultModel(),
                    p.getAllowedModels(),
                    p.getFallbackProviderName(),
                    p.getFallbackModel(),
                    p.isDefault(),
                    p.isEnabled()
            );
        }
    }
}

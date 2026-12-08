package com.aegis.gateway.routing;

import com.aegis.gateway.model.LlmProvider;
import com.aegis.gateway.model.ProviderType;
import com.aegis.gateway.repository.LlmProviderRepository;
import com.aegis.gateway.security.ApiKeyEncryptionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ProviderResolutionServiceTest {

    @Mock
    private LlmProviderRepository providerRepository;

    private ApiKeyEncryptionService encryptionService;
    private ProviderResolutionService service;

    @BeforeEach
    void setUp() {
        encryptionService = new ApiKeyEncryptionService("test-master-key");
        service = new ProviderResolutionService(
                providerRepository,
                encryptionService,
                new ObjectMapper(),
                "https://api.groq.com/openai",
                "/v1/chat/completions",
                "default-groq-key",
                true
        );
    }

    @Test
    void resolvesAdhocBaseUrlAndByokKey() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(ProviderResolutionService.HEADER_BASE_URL, "https://my-vllm.internal:8000");
        headers.set(ProviderResolutionService.HEADER_UPSTREAM_KEY, "sk-adhoc");

        ResolvedProvider resolved = service.resolve(
                UUID.randomUUID().toString(),
                headers,
                "{\"model\":\"meta-llama/Llama-3-70B\"}"
        );

        assertThat(resolved.providerName()).isEqualTo("adhoc");
        assertThat(resolved.fullChatUri().toString()).isEqualTo("https://my-vllm.internal:8000/v1/chat/completions");
        assertThat(resolved.apiKey()).isEqualTo("sk-adhoc");
        assertThat(resolved.requestedModel()).isEqualTo("meta-llama/Llama-3-70B");
    }

    @Test
    void resolvesProviderByModelPrefixAndStripsPrefix() {
        UUID tenantId = UUID.randomUUID();
        LlmProvider anthropic = new LlmProvider();
        anthropic.setName("anthropic");
        anthropic.setProviderType(ProviderType.ANTHROPIC);
        anthropic.setBaseUrl("https://api.anthropic.com");
        anthropic.setEncryptedApiKey(encryptionService.encrypt("sk-ant-123"));
        anthropic.setEnabled(true);

        when(providerRepository.findByTenantIdAndNameIgnoreCase(tenantId, "anthropic"))
                .thenReturn(Optional.of(anthropic));

        ResolvedProvider resolved = service.resolve(
                tenantId.toString(),
                new HttpHeaders(),
                "{\"model\":\"anthropic/claude-3-5-sonnet-20241022\"}"
        );

        assertThat(resolved.providerName()).isEqualTo("anthropic");
        assertThat(resolved.providerType()).isEqualTo(ProviderType.ANTHROPIC);
        assertThat(resolved.fullChatUri().toString()).isEqualTo("https://api.anthropic.com/v1/messages");
        assertThat(resolved.requestedModel()).isEqualTo("claude-3-5-sonnet-20241022");
        assertThat(resolved.apiKey()).isEqualTo("sk-ant-123");
    }

    @Test
    void rejectsDisallowedModelForProvider() {
        UUID tenantId = UUID.randomUUID();
        LlmProvider openai = new LlmProvider();
        openai.setName("openai");
        openai.setProviderType(ProviderType.OPENAI_COMPATIBLE);
        openai.setBaseUrl("https://api.openai.com");
        openai.setAllowedModels("gpt-4o-mini,gpt-4o");
        openai.setEnabled(true);

        when(providerRepository.findByTenantIdAndNameIgnoreCase(tenantId, "openai"))
                .thenReturn(Optional.of(openai));

        HttpHeaders headers = new HttpHeaders();
        headers.set(ProviderResolutionService.HEADER_PROVIDER, "openai");

        assertThatThrownBy(() -> service.resolve(
                tenantId.toString(),
                headers,
                "{\"model\":\"o1-preview\"}"
        ))
                .isInstanceOf(ProviderResolutionException.class)
                .satisfies(ex -> assertThat(((ProviderResolutionException) ex).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void fallsBackToDefaultApplicationConfigWhenNoDbProvidersExist() {
        UUID tenantId = UUID.randomUUID();
        when(providerRepository.findByTenantIdAndEnabledTrue(tenantId)).thenReturn(List.of());
        when(providerRepository.findByTenantIdIsNullAndEnabledTrue()).thenReturn(List.of());

        ResolvedProvider resolved = service.resolve(
                tenantId.toString(),
                new HttpHeaders(),
                "{\"model\":\"llama-3.3-70b-versatile\"}"
        );

        assertThat(resolved.providerName()).isEqualTo("default");
        assertThat(resolved.fullChatUri().toString()).isEqualTo("https://api.groq.com/openai/v1/chat/completions");
        assertThat(resolved.apiKey()).isEqualTo("default-groq-key");
        assertThat(resolved.requestedModel()).isEqualTo("llama-3.3-70b-versatile");
    }
}

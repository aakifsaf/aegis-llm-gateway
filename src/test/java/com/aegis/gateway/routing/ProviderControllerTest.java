package com.aegis.gateway.routing;

import com.aegis.gateway.model.LlmProvider;
import com.aegis.gateway.model.ProviderType;
import com.aegis.gateway.repository.LlmProviderRepository;
import com.aegis.gateway.security.ApiKeyEncryptionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ProviderControllerTest {

    @Mock
    private LlmProviderRepository providerRepository;

    private ApiKeyEncryptionService encryptionService;
    private ProviderController controller;

    @BeforeEach
    void setUp() {
        encryptionService = new ApiKeyEncryptionService("test-master-key");
        ProviderResolutionService resolutionService = new ProviderResolutionService(
                providerRepository,
                encryptionService,
                new ObjectMapper(),
                "https://api.groq.com/openai",
                "/v1/chat/completions",
                "default-key",
                true
        );
        controller = new ProviderController(providerRepository, resolutionService, encryptionService);
    }

    @Test
    void upsertEncryptsApiKeyAndMasksItInResponse() {
        UUID tenantId = UUID.randomUUID();
        when(providerRepository.findByTenantIdAndNameIgnoreCase(tenantId, "openai")).thenReturn(Optional.empty());
        when(providerRepository.findByTenantIdAndEnabledTrue(tenantId)).thenReturn(List.of());
        when(providerRepository.save(any(LlmProvider.class))).thenAnswer(inv -> {
            LlmProvider p = inv.getArgument(0);
            p.setId(UUID.randomUUID());
            return p;
        });

        var req = new ProviderController.UpsertProviderRequest(
                "OpenAI",
                ProviderType.OPENAI_COMPATIBLE,
                "https://api.openai.com",
                null,
                "sk-real-secret-key",
                null,
                null,
                "gpt-4o",
                "gpt-4o,gpt-4o-mini",
                null,
                null,
                true,
                true
        );

        var response = controller.upsertProvider(tenantId.toString(), req).block();

        assertThat(response).isNotNull();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var body = (ProviderController.ProviderResponse) response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.name()).isEqualTo("openai");
        assertThat(body.hasApiKey()).isTrue();
        assertThat(body.isDefault()).isTrue();

        ArgumentCaptor<LlmProvider> captor = ArgumentCaptor.forClass(LlmProvider.class);
        verify(providerRepository).save(captor.capture());
        assertThat(captor.getValue().getEncryptedApiKey()).startsWith("enc:v1:");
        assertThat(encryptionService.decrypt(captor.getValue().getEncryptedApiKey())).isEqualTo("sk-real-secret-key");
    }

    @Test
    void rejectsInvalidBaseUrl() {
        UUID tenantId = UUID.randomUUID();
        var req = new ProviderController.UpsertProviderRequest(
                "bad",
                ProviderType.OPENAI_COMPATIBLE,
                "ftp://invalid-scheme",
                null,
                "key",
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                true
        );

        var response = controller.upsertProvider(tenantId.toString(), req).block();
        assertThat(response).isNotNull();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}

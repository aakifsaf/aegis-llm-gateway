package com.aegis.gateway.routing;

import com.aegis.gateway.model.ProviderType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import static org.assertj.core.api.Assertions.assertThat;

class AnthropicAdapterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AnthropicAdapter adapter = new AnthropicAdapter(objectMapper);

    private final ResolvedProvider anthropicProvider = new ResolvedProvider(
            "anthropic",
            ProviderType.ANTHROPIC,
            "https://api.anthropic.com",
            "/v1/messages",
            "sk-ant-secret",
            "x-api-key",
            "",
            "claude-3-5-sonnet-20241022",
            null,
            null
    );

    @Test
    void convertsOpenAiRequestToAnthropicMessagesFormat() throws Exception {
        String openAiReq = """
                {
                  "model": "anthropic/claude-3-5-sonnet-20241022",
                  "temperature": 0.2,
                  "messages": [
                    {"role": "system", "content": "Be concise."},
                    {"role": "user", "content": "Hello!"}
                  ]
                }
                """;

        String adapted = adapter.adaptRequest(openAiReq, anthropicProvider);
        JsonNode root = objectMapper.readTree(adapted);

        assertThat(root.path("model").asText()).isEqualTo("claude-3-5-sonnet-20241022");
        assertThat(root.path("max_tokens").asInt()).isEqualTo(4096);
        assertThat(root.path("system").asText()).isEqualTo("Be concise.");
        assertThat(root.path("messages")).hasSize(1);
        assertThat(root.path("messages").get(0).path("role").asText()).isEqualTo("user");
    }

    @Test
    void convertsAnthropicResponseToOpenAiChatCompletionFormat() throws Exception {
        String anthropicResp = """
                {
                  "id": "msg_01XYZ",
                  "type": "message",
                  "role": "assistant",
                  "model": "claude-3-5-sonnet-20241022",
                  "content": [
                    {"type": "text", "text": "Hi there!"}
                  ],
                  "stop_reason": "end_turn",
                  "usage": {
                    "input_tokens": 12,
                    "output_tokens": 4
                  }
                }
                """;

        String adapted = adapter.adaptResponse(anthropicResp, anthropicProvider);
        JsonNode root = objectMapper.readTree(adapted);

        assertThat(root.path("id").asText()).isEqualTo("msg_01XYZ");
        assertThat(root.path("object").asText()).isEqualTo("chat.completion");
        assertThat(root.path("choices").get(0).path("message").path("content").asText()).isEqualTo("Hi there!");
        assertThat(root.path("choices").get(0).path("finish_reason").asText()).isEqualTo("stop");
        assertThat(root.path("usage").path("total_tokens").asInt()).isEqualTo(16);
    }

    @Test
    void appliesAnthropicHeaders() {
        HttpHeaders headers = new HttpHeaders();
        adapter.applyAuthHeaders(headers, anthropicProvider);

        assertThat(headers.getFirst("x-api-key")).isEqualTo("sk-ant-secret");
        assertThat(headers.getFirst("anthropic-version")).isEqualTo("2023-06-01");
    }
}

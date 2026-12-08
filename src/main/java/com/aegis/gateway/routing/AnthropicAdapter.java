package com.aegis.gateway.routing;

import com.aegis.gateway.model.ProviderType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/**
 * Translates OpenAI /v1/chat/completions payloads to/from Anthropic's /v1/messages API.
 */
@Component
public class AnthropicAdapter implements ProviderAdapter {

    private static final int DEFAULT_MAX_TOKENS = 4096;
    private static final String ANTHROPIC_VERSION = "2023-06-01";

    private final ObjectMapper objectMapper;

    public AnthropicAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean supports(ProviderType type) {
        return type == ProviderType.ANTHROPIC;
    }

    @Override
    public String adaptRequest(String openAiRequestJson, ResolvedProvider provider) {
        try {
            JsonNode src = objectMapper.readTree(openAiRequestJson);
            ObjectNode dst = objectMapper.createObjectNode();

            String model = (provider.requestedModel() != null && !provider.requestedModel().isBlank())
                    ? provider.requestedModel()
                    : src.path("model").asText();
            dst.put("model", model);

            int maxTokens = src.hasNonNull("max_tokens") ? src.path("max_tokens").asInt(DEFAULT_MAX_TOKENS)
                    : (src.hasNonNull("max_completion_tokens") ? src.path("max_completion_tokens").asInt(DEFAULT_MAX_TOKENS) : DEFAULT_MAX_TOKENS);
            dst.put("max_tokens", maxTokens);

            if (src.hasNonNull("temperature")) {
                dst.put("temperature", src.path("temperature").asDouble());
            }
            if (src.hasNonNull("top_p")) {
                dst.put("top_p", src.path("top_p").asDouble());
            }
            if (src.hasNonNull("stream")) {
                dst.put("stream", src.path("stream").asBoolean());
            }
            if (src.hasNonNull("stop")) {
                JsonNode stopNode = src.path("stop");
                ArrayNode stopSequences = dst.putArray("stop_sequences");
                if (stopNode.isArray()) {
                    stopNode.forEach(stopSequences::add);
                } else if (stopNode.isTextual()) {
                    stopSequences.add(stopNode.asText());
                }
            }

            StringBuilder systemPrompt = new StringBuilder();
            ArrayNode outMessages = dst.putArray("messages");
            JsonNode inMessages = src.path("messages");
            if (inMessages.isArray()) {
                for (JsonNode msg : inMessages) {
                    String role = msg.path("role").asText("user");
                    JsonNode contentNode = msg.path("content");
                    if ("system".equalsIgnoreCase(role)) {
                        String text = contentNode.isTextual() ? contentNode.asText() : contentNode.toString();
                        if (!text.isEmpty()) {
                            if (!systemPrompt.isEmpty()) {
                                systemPrompt.append("\n");
                            }
                            systemPrompt.append(text);
                        }
                    } else {
                        ObjectNode outMsg = outMessages.addObject();
                        outMsg.put("role", "assistant".equalsIgnoreCase(role) ? "assistant" : "user");
                        outMsg.set("content", contentNode);
                    }
                }
            }

            if (!systemPrompt.isEmpty()) {
                dst.put("system", systemPrompt.toString());
            }

            return objectMapper.writeValueAsString(dst);
        } catch (Exception e) {
            return openAiRequestJson;
        }
    }

    @Override
    public String adaptResponse(String providerResponseJson, ResolvedProvider provider) {
        if (providerResponseJson == null || providerResponseJson.isBlank()) {
            return providerResponseJson;
        }
        try {
            JsonNode src = objectMapper.readTree(providerResponseJson);
            // If it already looks like an OpenAI response or an error payload without content array, return as-is
            if (src.has("choices") || !src.has("content")) {
                return providerResponseJson;
            }

            ObjectNode dst = objectMapper.createObjectNode();
            String id = src.path("id").asText("chatcmpl-" + UUID.randomUUID().toString().substring(0, 8));
            dst.put("id", id);
            dst.put("object", "chat.completion");
            dst.put("created", Instant.now().getEpochSecond());
            dst.put("model", src.path("model").asText(provider.requestedModel() != null ? provider.requestedModel() : ""));

            StringBuilder contentBuilder = new StringBuilder();
            JsonNode contentArray = src.path("content");
            if (contentArray.isArray()) {
                for (JsonNode block : contentArray) {
                    if ("text".equals(block.path("type").asText("text"))) {
                        contentBuilder.append(block.path("text").asText(""));
                    }
                }
            }

            ArrayNode choices = dst.putArray("choices");
            ObjectNode choice = choices.addObject();
            choice.put("index", 0);
            ObjectNode message = choice.putObject("message");
            message.put("role", "assistant");
            message.put("content", contentBuilder.toString());
            choice.put("finish_reason", mapStopReason(src.path("stop_reason").asText("end_turn")));

            JsonNode usageIn = src.path("usage");
            int inputTokens = usageIn.path("input_tokens").asInt(0);
            int outputTokens = usageIn.path("output_tokens").asInt(0);
            ObjectNode usageOut = dst.putObject("usage");
            usageOut.put("prompt_tokens", inputTokens);
            usageOut.put("completion_tokens", outputTokens);
            usageOut.put("total_tokens", inputTokens + outputTokens);

            return objectMapper.writeValueAsString(dst);
        } catch (Exception e) {
            return providerResponseJson;
        }
    }

    @Override
    public void applyAuthHeaders(HttpHeaders headers, ResolvedProvider provider) {
        if (provider.apiKey() != null && !provider.apiKey().isBlank()) {
            String headerName = (provider.authHeaderName() != null && !provider.authHeaderName().isBlank())
                    ? provider.authHeaderName()
                    : "x-api-key";
            String prefix = provider.authPrefix() != null ? provider.authPrefix() : "";
            headers.set(headerName, prefix + provider.apiKey());
        }
        headers.set("anthropic-version", ANTHROPIC_VERSION);
    }

    private static String mapStopReason(String stopReason) {
        return switch (stopReason) {
            case "max_tokens" -> "length";
            case "tool_use" -> "tool_calls";
            default -> "stop";
        };
    }
}

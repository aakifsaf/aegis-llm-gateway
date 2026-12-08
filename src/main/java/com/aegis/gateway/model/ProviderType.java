package com.aegis.gateway.model;

/**
 * Supported upstream LLM API wire protocols.
 */
public enum ProviderType {
    /** Standard OpenAI /v1/chat/completions compatible API (OpenAI, Groq, Together, OpenRouter, DeepSeek, vLLM, Gemini OpenAI endpoint). */
    OPENAI_COMPATIBLE,
    /** Anthropic Messages API (/v1/messages). */
    ANTHROPIC,
    /** Local or remote Ollama (/v1/chat/completions). */
    OLLAMA
}

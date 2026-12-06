package com.account0.llm;

/**
 * One model reply. {@code provider} / {@code requestId} come from router0's {@code X-Router0-Provider} /
 * {@code X-Router0-Request-Id} headers (null when unknown, e.g. fakes and the UI-gate stub).
 */
public record LlmResponse(String text, long inputTokens, long outputTokens, String stopReason, String provider, String requestId) {
    public LlmResponse(String text, long inputTokens, long outputTokens, String stopReason) {
        this(text, inputTokens, outputTokens, stopReason, null, null);
    }
}

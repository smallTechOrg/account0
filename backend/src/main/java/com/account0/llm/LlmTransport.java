package com.account0.llm;

/** The wire. Real implementation = {@link Router0HttpTransport}; tests substitute a fake. */
public interface LlmTransport {
    LlmResponse send(LlmRequest req) throws LlmException;
}

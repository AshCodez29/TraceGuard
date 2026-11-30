package com.traceguard.ai;

public class GeminiProviderException extends RuntimeException {
    private final String code;

    public GeminiProviderException(String code) {
        super("Gemini recommendation provider request failed");
        this.code = code;
    }

    public GeminiProviderException(String code, Throwable cause) {
        super("Gemini recommendation provider request failed", cause);
        this.code = code;
    }

    public String code() { return code; }
}

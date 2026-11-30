package com.traceguard.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "traceguard.ai.gemini")
public class GeminiProperties {
    private String apiKey = "";
    private String model = "gemini-3.8-flash";
    private long timeoutMillis = 20_000;
    private int batchSize = 5;
    private int maxFindingsPerScan = 100;

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey == null ? "" : apiKey.trim(); }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public long getTimeoutMillis() { return timeoutMillis; }
    public void setTimeoutMillis(long timeoutMillis) { this.timeoutMillis = timeoutMillis; }
    public int getBatchSize() { return batchSize; }
    public void setBatchSize(int batchSize) { this.batchSize = batchSize; }
    public int getMaxFindingsPerScan() { return maxFindingsPerScan; }
    public void setMaxFindingsPerScan(int maxFindingsPerScan) { this.maxFindingsPerScan = maxFindingsPerScan; }

    public void validate() {
        if (timeoutMillis < 1 || timeoutMillis > 120_000) throw new IllegalArgumentException("Gemini timeout must be between 1 and 120000 ms");
        if (batchSize < 1 || batchSize > 10) throw new IllegalArgumentException("Gemini batch size must be between 1 and 10");
        if (maxFindingsPerScan < 1 || maxFindingsPerScan > 500) throw new IllegalArgumentException("Maximum recommendation finding count must be between 1 and 500");
        if (model == null || !model.matches("[A-Za-z0-9._-]{1,80}")) throw new IllegalArgumentException("Gemini model name is invalid");
    }
}

package com.traceguard.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "traceguard.ai.gemini")
public class GeminiProperties {
    private String apiKey = "";
    private String model = "gemini-3.8-flash";
    private long timeoutMillis = 20_000;
    private long overallDeadlineMillis = 120_000;
    private int batchSize = 5;
    private int maxFindingsPerScan = 100;
    private int maxConcurrentGenerations = 2;
    private long maxActiveRunAgeMillis = 600_000;

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey == null ? "" : apiKey.trim(); }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public long getTimeoutMillis() { return timeoutMillis; }
    public void setTimeoutMillis(long timeoutMillis) { this.timeoutMillis = timeoutMillis; }
    public long getOverallDeadlineMillis() { return overallDeadlineMillis; }
    public void setOverallDeadlineMillis(long overallDeadlineMillis) { this.overallDeadlineMillis = overallDeadlineMillis; }
    public int getBatchSize() { return batchSize; }
    public void setBatchSize(int batchSize) { this.batchSize = batchSize; }
    public int getMaxFindingsPerScan() { return maxFindingsPerScan; }
    public void setMaxFindingsPerScan(int maxFindingsPerScan) { this.maxFindingsPerScan = maxFindingsPerScan; }
    public int getMaxConcurrentGenerations() { return maxConcurrentGenerations; }
    public void setMaxConcurrentGenerations(int maxConcurrentGenerations) { this.maxConcurrentGenerations = maxConcurrentGenerations; }
    public long getMaxActiveRunAgeMillis() { return maxActiveRunAgeMillis; }
    public void setMaxActiveRunAgeMillis(long maxActiveRunAgeMillis) { this.maxActiveRunAgeMillis = maxActiveRunAgeMillis; }

    public void validate() {
        if (timeoutMillis < 1 || timeoutMillis > 120_000) throw new IllegalArgumentException("Gemini timeout must be between 1 and 120000 ms");
        if (overallDeadlineMillis < 1_000 || overallDeadlineMillis > 600_000) throw new IllegalArgumentException("Gemini overall deadline must be between 1000 and 600000 ms");
        if (batchSize < 1 || batchSize > 10) throw new IllegalArgumentException("Gemini batch size must be between 1 and 10");
        if (maxFindingsPerScan < 1 || maxFindingsPerScan > 500) throw new IllegalArgumentException("Maximum recommendation finding count must be between 1 and 500");
        if (maxConcurrentGenerations < 1 || maxConcurrentGenerations > 8) throw new IllegalArgumentException("Maximum concurrent generations must be between 1 and 8");
        long minimumActiveAge = Math.max(overallDeadlineMillis, timeoutMillis) * 2;
        if (maxActiveRunAgeMillis < minimumActiveAge || maxActiveRunAgeMillis > 7_200_000) {
            throw new IllegalArgumentException("Maximum active-run age must be at least twice the generation deadline and no more than two hours");
        }
        if (model == null || !model.matches("[A-Za-z0-9._-]{1,80}")) throw new IllegalArgumentException("Gemini model name is invalid");
    }
}

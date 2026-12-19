package com.yorijori.order.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Outbox → Redis Streams 발행 설정 (application.yml의 events.outbox).
 * streams에 등록된 eventType만 외부 스트림으로 발행한다 (내부 기록용 CartItemsAdded 등은 제외).
 */
@Component
@ConfigurationProperties(prefix = "events.outbox")
public class OutboxProperties {

    private boolean enabled = true;
    private long pollDelayMs = 1000;
    private int batchSize = 50;
    private int maxAttempts = 10;
    private Map<String, String> streams = new LinkedHashMap<>();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getPollDelayMs() {
        return pollDelayMs;
    }

    public void setPollDelayMs(long pollDelayMs) {
        this.pollDelayMs = pollDelayMs;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(int maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public Map<String, String> getStreams() {
        return streams;
    }

    public void setStreams(Map<String, String> streams) {
        this.streams = streams == null ? new LinkedHashMap<>() : new LinkedHashMap<>(streams);
    }
}

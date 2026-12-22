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
    /**
     * 발행 stream 길이 상한 (XADD MAXLEN ~). 0 이하면 자르지 않는다.
     * 정하는 법: 피크 발행률 × 소비자 장애를 버틸 시간 + 여유분. 넘으면 오래된 것부터 잘리고,
     * 잘린 이벤트는 outbox_event에서 같은 eventId로 다시 발행한다 (OutboxRepository.requeue).
     */
    private long maxLen = 100_000;
    private Map<String, String> streams = new LinkedHashMap<>();

    public long getMaxLen() {
        return maxLen;
    }

    public void setMaxLen(long maxLen) {
        this.maxLen = maxLen;
    }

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

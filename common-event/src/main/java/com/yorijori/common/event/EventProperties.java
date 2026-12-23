package com.yorijori.common.event;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 공통 이벤트 설정 (events.*). 스트림 · 이벤트 · 그룹 이름에는 기본값이 없다.
 *
 * @param enabled        false면 구독과 발행 스레드를 띄우지 않는다. outbox 기록은 그대로 된다
 * @param group          consumer group 이름. 구독이 있으면 필수
 * @param retryDelay     장애가 났을 때 다시 시도하는 간격
 * @param maxAttempts    장애가 아닌 처리 실패를 몇 번까지 시도하고 격리할지
 * @param maxLen         발행 스트림 길이 제한 (XADD MAXLEN ~)
 * @param maxLenByStream 스트림별로 덮어쓸 길이 제한
 * @param deadMaxLen     격리 스트림 길이 제한
 * @param deadStream     격리 스트림 이름 규칙. {stream}과 {group}을 바꿔 넣는다
 */
// TODO(team): 격리 스트림 이름 규칙. community "{stream}:{group}:dead", order #42 "{stream}:dead", CLAUDE.md "{stream}-dlq"로 갈려 있다
@ConfigurationProperties("events")
public record EventProperties(
        @DefaultValue("true") boolean enabled,
        String group,
        @DefaultValue("3s") Duration retryDelay,
        @DefaultValue("5") int maxAttempts,
        @DefaultValue("10000") long maxLen,
        @DefaultValue Map<String, Long> maxLenByStream,
        @DefaultValue("1000") long deadMaxLen,
        @DefaultValue("{stream}:{group}:dead") String deadStream,
        @DefaultValue Outbox outbox) {

    /**
     * @param enabled     false면 발행 스레드를 띄우지 않는다
     * @param pollDelay   발행할 이벤트가 없을 때 다시 확인하는 간격
     * @param batchSize   한 번에 꺼낼 건수
     * @param maxAttempts 이벤트 자체 문제로 실패할 때 몇 번까지 시도하고 멈출지 (장애는 세지 않는다)
     * @param streams     eventType별 발행 스트림. 여기 없는 eventType은 발행하지 않는다
     */
    public record Outbox(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("1s") Duration pollDelay,
            @DefaultValue("50") int batchSize,
            @DefaultValue("10") int maxAttempts,
            @DefaultValue Map<String, String> streams) {
    }

    public EventProperties {
        requirePositive("events.max-len", maxLen);
        requirePositive("events.dead-max-len", deadMaxLen);
        maxLenByStream.forEach((stream, value) -> requirePositive("events.max-len-by-stream." + stream, value));
    }

    long maxLenOf(String stream) {
        return maxLenByStream.getOrDefault(stream, maxLen);
    }

    String deadStreamOf(String stream) {
        return deadStream.replace("{stream}", stream).replace("{group}", group);
    }

    private static void requirePositive(String name, long value) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + "은 1 이상이어야 합니다. 길이 제한 없이 발행하지 않습니다.");
        }
    }
}

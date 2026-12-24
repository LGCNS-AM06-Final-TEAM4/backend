package com.yorijori.common.event;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 공통 이벤트 설정 (events.*). 스트림 · 이벤트 · 그룹 이름에는 기본값이 없다.
 *
 * @param enabled        false면 구독과 발행 스레드를 띄우지 않는다. outbox 기록은 그대로 된다
 * @param group          consumer group 이름. 구독이 있으면 필수
 * @param retryDelay     장애가 났을 때 다시 시도하는 간격
 * @param maxAttempts    장애가 아닌 처리 실패를 몇 번까지 시도하고 격리할지
 * @param ignored        스트림별로 일부러 받지 않는 eventType. 구독하지도 않고 여기에도 없으면 "모르는 이벤트"로 본다
 * @param unknownHold    모르는 이벤트를 ACK하지 않고 둘 시간. 배포로 뜨는 새 태스크가 그 안에 이어받고, 지나면 격리한다
 * @param maxLen         발행 스트림 길이 제한 (XADD MAXLEN ~)
 * @param maxLenByStream 스트림별로 덮어쓸 길이 제한
 * @param deadMaxLen     격리 스트림 길이 제한
 * @param deadStream     격리 스트림 이름 규칙. {stream}과 {group}을 바꿔 넣는다
 */
@ConfigurationProperties("events")
public record EventProperties(
        @DefaultValue("true") boolean enabled,
        String group,
        @DefaultValue("3s") Duration retryDelay,
        @DefaultValue("5") int maxAttempts,
        @DefaultValue Map<String, Set<String>> ignored,
        @DefaultValue("30m") Duration unknownHold,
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

        public Outbox {
            requirePositive("events.outbox.poll-delay", pollDelay);
            requirePositive("events.outbox.batch-size", batchSize);
        }
    }

    public EventProperties {
        requirePositive("events.retry-delay", retryDelay);
        requirePositive("events.unknown-hold", unknownHold);
        requirePositive("events.max-len", maxLen);
        requirePositive("events.dead-max-len", deadMaxLen);
        maxLenByStream.forEach((stream, value) -> requirePositive("events.max-len-by-stream." + stream, value));
    }

    Set<String> ignoredTypesOf(String stream) {
        return ignored.getOrDefault(stream, Set.of());
    }

    long maxLenOf(String stream) {
        return maxLenByStream.getOrDefault(stream, maxLen);
    }

    String deadStreamOf(String stream) {
        return deadStream.replace("{stream}", stream).replace("{group}", group);
    }

    private static void requirePositive(String name, Duration value) {
        requirePositive(name + "(ms)", value.toMillis());
    }

    private static void requirePositive(String name, long value) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " 값은 1 이상이어야 합니다.");
        }
    }
}

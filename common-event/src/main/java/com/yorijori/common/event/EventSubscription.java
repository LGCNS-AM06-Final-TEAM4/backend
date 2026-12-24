package com.yorijori.common.event;

/**
 * 구독 하나. 서비스가 빈으로 등록하면 같은 stream의 구독을 묶어 스레드 하나로 읽는다.
 *
 * @param stream        스트림 이름 (설정값으로 넘긴다)
 * @param eventType     봉투의 eventType (설정값으로 넘긴다)
 * @param consumerName  inbox_event.consumer_name. 바꾸면 이미 처리한 이벤트를 다시 처리하므로 한 번 정하면 바꾸지 않는다
 * @param sourceService 발행 서비스 이름 (inbox_event.source_service)
 * @param selfManaged   true면 트랜잭션과 inbox 기록을 handler가 직접 한다
 */
public record EventSubscription(String stream, String eventType, String consumerName, String sourceService,
                                boolean selfManaged, EventHandler handler) {

    public EventSubscription {
        requireText("stream", stream);
        requireText("eventType", eventType);
        requireText("consumerName", consumerName);
        requireText("sourceService", sourceService);
    }

    /** 기본. inbox 기록과 handler를 한 트랜잭션으로 묶고, 이미 처리한 eventId면 handler를 부르지 않는다. */
    public static EventSubscription of(String stream, String eventType, String consumerName, String sourceService,
                                       EventHandler handler) {
        return new EventSubscription(stream, eventType, consumerName, sourceService, false, handler);
    }

    /**
     * 트랜잭션을 여러 번 나눠 커밋해야 하는 처리용 (예: 탈퇴 차단을 먼저 커밋).
     * handler가 마지막 트랜잭션에서 {@link EventInbox#markProcessed}를 불러 중복을 막아야 한다.
     */
    public static EventSubscription selfManaged(String stream, String eventType, String consumerName,
                                                String sourceService, EventHandler handler) {
        return new EventSubscription(stream, eventType, consumerName, sourceService, true, handler);
    }

    private static void requireText(String name, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("이벤트 구독 설정에 " + name + " 값이 없습니다.");
        }
    }
}

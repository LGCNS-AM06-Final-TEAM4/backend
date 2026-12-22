package com.yorijori.common.event;

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 모든 이벤트의 공통 봉투 (API 명세서 '서비스 간 연동'). 필드 표는 common-event/README.md에 있다.
 *
 * <p>길이 제한은 inbox_event · outbox_event 컬럼과 같다. occurredAt은 어느 오프셋으로 받아도 UTC로 바꾼다.
 */
public record EventEnvelope(String eventId, String eventType, String aggregateType, String aggregateId,
                            long aggregateRevision, String schemaVersion, OffsetDateTime occurredAt, String payload) {

    public EventEnvelope {
        requireText("eventId", eventId, 64);
        requireText("eventType", eventType, 100);
        requireText("aggregateType", aggregateType, 60);
        requireText("aggregateId", aggregateId, 64);
        requireText("schemaVersion", schemaVersion, 30);
        requireText("payload", payload, Integer.MAX_VALUE);
        if (occurredAt == null) {
            throw new InvalidEventException("occurredAt 없음");
        }
        occurredAt = occurredAt.withOffsetSameInstant(ZoneOffset.UTC);
        if (!isJsonObject(payload)) {
            throw new InvalidEventException("payload가 JSON 객체가 아님");
        }
    }

    /** 스트림에서 받은 필드를 검증해 봉투로 바꾼다. */
    public static EventEnvelope from(Map<String, String> fields) {
        return new EventEnvelope(fields.get("eventId"), fields.get("eventType"), fields.get("aggregateType"),
                fields.get("aggregateId"), revision(fields.get("aggregateRevision")), fields.get("schemaVersion"),
                time(fields.get("occurredAt")), fields.get("payload"));
    }

    /** 스트림에 넣을 필드. 값은 모두 문자열이다. */
    public Map<String, String> toFields() {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("eventId", eventId);
        fields.put("eventType", eventType);
        fields.put("aggregateType", aggregateType);
        fields.put("aggregateId", aggregateId);
        fields.put("aggregateRevision", Long.toString(aggregateRevision));
        fields.put("schemaVersion", schemaVersion);
        fields.put("occurredAt", occurredAt.toInstant().toString()); // 항상 "...Z"
        fields.put("payload", payload);
        return fields;
    }

    private static void requireText(String name, String value, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new InvalidEventException(name + " 없음");
        }
        if (value.length() > maxLength) {
            throw new InvalidEventException(name + " 길이 초과: 최대 " + maxLength + "자");
        }
    }

    private static long revision(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new InvalidEventException("aggregateRevision이 숫자가 아님");
        }
    }

    private static OffsetDateTime time(String value) {
        if (value == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value);
        } catch (DateTimeException e) {
            throw new InvalidEventException("occurredAt 형식 오류");
        }
    }

    private static boolean isJsonObject(String payload) {
        try {
            return JsonMapper.shared().readTree(payload).isObject();
        } catch (JacksonException e) {
            return false;
        }
    }
}

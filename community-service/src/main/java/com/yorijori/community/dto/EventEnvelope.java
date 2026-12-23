package com.yorijori.community.dto;

import com.yorijori.community.exception.InvalidEventException;
import java.util.Map;

/** 모든 이벤트의 공통 봉투 중 community가 쓰는 값 (API 명세서 '서비스 간 연동'). */
public record EventEnvelope(String eventId, String aggregateId, long aggregateRevision, String payload) {

    public static EventEnvelope from(Map<String, String> fields) {
        String revision = required(fields, "aggregateRevision");
        try {
            return new EventEnvelope(required(fields, "eventId"), required(fields, "aggregateId"),
                    Long.parseLong(revision), required(fields, "payload"));
        } catch (NumberFormatException e) {
            throw new InvalidEventException("aggregateRevision이 숫자가 아님: " + revision);
        }
    }

    private static String required(Map<String, String> fields, String name) {
        String value = fields.get(name);
        if (value == null || value.isBlank()) {
            throw new InvalidEventException(name + " 없음");
        }
        return value;
    }
}

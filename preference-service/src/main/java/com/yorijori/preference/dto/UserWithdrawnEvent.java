package com.yorijori.preference.dto;

import com.yorijori.common.event.EventEnvelope;
import com.yorijori.common.event.InvalidEventException;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 검증을 마친 EVT-001. 예외 메시지는 격리 스트림에 남으므로 받은 값을 넣지 않는다. */
public record UserWithdrawnEvent(String requestId, String userId, String lifecycleKey) {
    private static final String SCHEMA_VERSION = "1";
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    public static UserWithdrawnEvent from(EventEnvelope event) {
        if (!SCHEMA_VERSION.equals(event.schemaVersion())) {
            throw new InvalidEventException("지원하지 않는 schemaVersion");
        }
        JsonNode payload = JSON.readTree(event.payload());
        var request = new UserWithdrawnEvent(id(payload, "requestId"), id(payload, "userId"),
                id(payload, "lifecycleKey"));
        if (!request.userId().equals(event.aggregateId())) {
            throw new InvalidEventException("userId와 aggregateId 불일치");
        }
        // 재가입하면 userId가 새로 발급되므로 Identity는 userId를 계정 수명 키로 보낸다.
        if (!request.lifecycleKey().equals(request.userId())) {
            throw new InvalidEventException("userId와 lifecycleKey 불일치");
        }
        try {
            OffsetDateTime.parse(text(payload, "withdrawnAt"));
        } catch (DateTimeException e) {
            throw new InvalidEventException("withdrawnAt 형식 오류");
        }
        return request;
    }

    private static String text(JsonNode payload, String name) {
        JsonNode value = payload.path(name);
        if (!value.isString()) throw new InvalidEventException(name + " 없음 또는 문자열 아님");
        return value.asString();
    }

    // ServiceRequestAuth가 회원 ID로 받는 형식과 같아야 차단 대상이 실제 요청과 어긋나지 않는다.
    private static String id(JsonNode payload, String name) {
        String value = text(payload, name);
        if (value.isBlank() || value.length() > 64 || value.contains(",")
                || value.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            throw new InvalidEventException(name + " 형식 오류");
        }
        return value;
    }
}

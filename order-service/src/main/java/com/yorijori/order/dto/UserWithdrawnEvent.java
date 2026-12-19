package com.yorijori.order.dto;

import com.yorijori.order.domain.InvalidEventException;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

/** EVT-001 회원 탈퇴 이벤트의 payload (팀 API 명세서 '서비스 간 연동'). */
public record UserWithdrawnEvent(String requestId, String userId, String withdrawnAt, String lifecycleKey) {

    public void validate() {
        text("requestId", requestId, 64);
        text("userId", userId, 64);
        text("lifecycleKey", lifecycleKey, 255);
        withdrawnTime();
    }

    public OffsetDateTime withdrawnTime() {
        try {
            return OffsetDateTime.parse(withdrawnAt);
        } catch (DateTimeParseException | NullPointerException e) {
            throw new InvalidEventException("withdrawnAt: ISO-8601 시각 (예: 2026-12-19T14:30:00+09:00)");
        }
    }

    private static void text(String name, String value, int max) {
        if (value == null || value.isBlank() || value.length() > max) {
            throw new InvalidEventException(name + ": 1~" + max + "자 필수");
        }
    }
}

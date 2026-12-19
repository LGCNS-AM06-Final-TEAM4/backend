package com.yorijori.order.dto;

import com.yorijori.common.exception.ErrorCode;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * 팀 API 명세서의 오류 형식: { code, message, status, traceId, timestamp }
 * common의 ErrorResponse(code, message)와 어느 쪽으로 맞출지 팀에서 정하면 바꾼다.
 */
public record ErrorResponse(String code, String message, int status, String traceId, String timestamp) {

    private static final ZoneOffset KST = ZoneOffset.ofHours(9);

    public static ErrorResponse of(ErrorCode code, String message) {
        return of(code.status(), code.code(), message);
    }

    public static ErrorResponse of(int status, String code, String message) {
        return new ErrorResponse(code, message, status, UUID.randomUUID().toString(),
                OffsetDateTime.now(KST).truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
    }
}

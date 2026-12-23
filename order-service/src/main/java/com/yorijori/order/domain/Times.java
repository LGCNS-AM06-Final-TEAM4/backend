package com.yorijori.order.domain;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/**
 * 시각 규칙 (팀 API 명세서 개요 › 요청·응답 형식): 응답·이벤트의 시각은 ISO-8601 UTC, 초 단위
 * (예: 2026-12-19T02:25:26Z). 서버가 만드는 "지금"도 UTC로 잡는다.
 * 한국 날짜 경계가 필요한 곳(예: PREF-019의 자정)은 호출하는 쪽이 UTC로 바꿔 보낸다.
 */
public final class Times {

    private Times() {
    }

    /** 지금 (UTC, 초 단위). DB에 넣는 시각과 응답·이벤트에 내보내는 시각을 같게 하려고 초 아래는 버린다. */
    public static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }

    /** 응답·이벤트용 문자열. null이면 null. 어느 오프셋으로 읽었든 UTC "Z"로 바꾼다. */
    public static String iso(OffsetDateTime t) {
        return t == null ? null : t.withOffsetSameInstant(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }
}

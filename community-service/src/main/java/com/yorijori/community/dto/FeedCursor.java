package com.yorijori.community.dto;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 목록에서 마지막으로 보낸 피드의 위치. 클라이언트에는 뜻을 알 필요가 없는 문자열로 준다. */
public record FeedCursor(FeedSort sort, int likeCount, Instant publishedAt, String feedId) {

    // 정렬|좋아요 수|게시 시각(마이크로초)|피드 ID. 자릿수를 제한해 DB가 받지 못하는 값을 막는다
    private static final Pattern FORMAT = Pattern.compile("(POPULAR|LATEST)\\|(\\d{1,9})\\|(\\d{1,18})\\|([\\w-]{1,64})");

    public String encode() {
        // PostgreSQL이 저장하는 정밀도(마이크로초)를 그대로 담아야 같은 초에 올린 피드가 빠지지 않는다
        long micros = ChronoUnit.MICROS.between(Instant.EPOCH, publishedAt);
        String value = sort + "|" + likeCount + "|" + micros + "|" + feedId;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    /** 형식이 틀리거나 다른 정렬에서 받은 커서면 400이다. */
    public static FeedCursor decode(String cursor, FeedSort sort) {
        Matcher matcher = FORMAT.matcher(decodeBase64(cursor));
        if (!matcher.matches() || !matcher.group(1).equals(sort.name())) {
            throw invalid();
        }
        return new FeedCursor(sort, Integer.parseInt(matcher.group(2)),
                Instant.EPOCH.plus(Long.parseLong(matcher.group(3)), ChronoUnit.MICROS), matcher.group(4));
    }

    private static String decodeBase64(String cursor) {
        try {
            return new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }

    private static BusinessException invalid() {
        return new BusinessException(CommonErrorCode.VALIDATION_ERROR);
    }
}

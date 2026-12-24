package com.yorijori.community.exception;

import com.yorijori.common.exception.ErrorCode;
import lombok.RequiredArgsConstructor;

/** community-service에서만 쓰는 에러 코드 (API 명세서 community-service 탭). */
@RequiredArgsConstructor
public enum CommunityErrorCode implements ErrorCode {

    CANNOT_BOOKMARK_OWN_FEED(403, "본인 피드는 저장할 수 없습니다."),
    FEED_NOT_FOUND(404, "피드를 찾을 수 없습니다.");

    private final int status;
    private final String message;

    @Override
    public int status() {
        return status;
    }

    @Override
    public String code() {
        return name();
    }

    @Override
    public String message() {
        return message;
    }
}

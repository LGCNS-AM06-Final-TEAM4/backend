package com.yorijori.identity.exception;

import com.yorijori.common.exception.ErrorCode;
import lombok.RequiredArgsConstructor;

// API 명세서 API-ID-006, API-ID-007, API-ID-I01의 에러 코드
@RequiredArgsConstructor
public enum UserErrorCode implements ErrorCode {

    INVALID_NICKNAME_FORMAT(400, "닉네임은 한글·영문·숫자 2~10자로 입력해 주세요"),
    NO_CHANGES(400, "바뀐 내용이 없어요"),
    IMAGE_TYPE_NOT_ALLOWED(400, "PNG, JPG, JPEG 사진만 올릴 수 있어요"),
    NICKNAME_DUPLICATED(409, "이미 쓰고 있는 닉네임이에요"),
    IMAGE_TOO_LARGE(413, "사진은 5MB까지 올릴 수 있어요"),
    WITHDRAWAL_NOT_AGREED(400, "탈퇴 안내에 동의해 주세요"),
    WITHDRAWAL_FAILED(500, "잠시 후 다시 시도해 주세요"),
    TOO_MANY_IDS(400, "한 번에 조회할 수 있는 사용자 수를 넘었습니다.");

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

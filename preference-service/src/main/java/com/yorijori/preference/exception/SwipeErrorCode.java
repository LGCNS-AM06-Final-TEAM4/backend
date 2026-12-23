package com.yorijori.preference.exception;

import com.yorijori.common.exception.ErrorCode;

public enum SwipeErrorCode implements ErrorCode {
    STALE_EPOCH(409, "초기화 이전 요청입니다."),
    STALE_SCOPE(409, "탐색 세션을 다시 확인해 주세요."),
    STALE_REVISION(409, "최신 상태를 다시 조회해 주세요."),
    STALE_EXPOSURE(409, "현재 카드와 일치하지 않습니다."),
    EXPOSURE_REQUIRED(409, "현재 카드 표시를 먼저 확인해 주세요."),
    SAFETY_ADVANCE_REQUIRED(409, "접수한 안전 제외를 먼저 완료해 주세요."),
    NO_NEXT_CARD(409, "다음 카드가 없습니다."),
    CARD_NOT_READY(503, "카드를 준비 중입니다."),
    CARDS_NOT_READY(503, "다음 카드를 준비 중입니다."),
    PRODUCT_NOT_FOUND(404, "상품이 없습니다."),
    NOTHING_TO_UNDO(409, "되돌릴 행동이 없습니다."),
    NOT_UNDOABLE(409, "되돌릴 수 없는 행동입니다."),
    RESTORE_NOT_ALLOWED(409, "이전 카드를 다시 표시할 수 없습니다.");

    private final int status;
    private final String message;

    SwipeErrorCode(int status, String message) {
        this.status = status;
        this.message = message;
    }

    public int status() { return status; }
    public String code() { return name(); }
    public String message() { return message; }
}

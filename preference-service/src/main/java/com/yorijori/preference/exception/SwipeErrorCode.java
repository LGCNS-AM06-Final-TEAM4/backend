package com.yorijori.preference.exception;

import com.yorijori.common.exception.ErrorCode;

public enum SwipeErrorCode implements ErrorCode {
    PERSONAL_REQUIRES_ALL_CATEGORY(400, "내 취향은 전체에서만 사용할 수 있습니다."),
    PERSONAL_LOCKED(403, "내 취향이 잠겨 있습니다."),
    ANCHOR_UNAVAILABLE(409, "기준 상품부터 이어볼 수 없습니다."),
    CURSOR_INVALID(409, "목록 위치가 유효하지 않습니다."),
    INVALID_ACTION(400, "지원하지 않는 안내 동작입니다."),
    CLAIM_REQUIRED(400, "안내 표시 토큰이 필요합니다."),
    STALE_CLAIM(409, "현재 안내 표시 권한이 없습니다."),
    GUIDE_STATE_CONFLICT(409, "안내 표시 순서를 확인해 주세요."),
    NOT_UNLOCKED(409, "먼저 내 취향을 해금해 주세요."),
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
    REASON_NOT_FOUND(404, "표시할 추천 이유가 없습니다."),
    REASON_UNAVAILABLE(503, "추천 이유를 확인할 수 없습니다."),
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

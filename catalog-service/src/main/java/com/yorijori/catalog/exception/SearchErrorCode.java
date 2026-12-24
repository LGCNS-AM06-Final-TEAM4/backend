package com.yorijori.catalog.exception;

import com.yorijori.common.exception.ErrorCode;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public enum SearchErrorCode implements ErrorCode {
    SAFETY_CONTEXT_NOT_READY(503, "알레르기 판정을 준비하지 못했어요"),
    POPULAR_SEARCH_NOT_READY(503, "지금 많이 찾는 상품을 아직 준비하지 못했어요"),
    SEARCH_HISTORY_NOT_READY(503, "검색 계정 또는 이력 상태를 확인하지 못했어요"),
    INGREDIENT_DATA_NOT_READY(503, "검수된 재료 사전과 연결을 확인하지 못했어요"),
    ACCOUNT_BLOCKED(403, "탈퇴한 계정은 검색할 수 없어요"),
    COMMAND_PAYLOAD_MISMATCH(422, "같은 요청 ID에 다른 검색 조건을 사용할 수 없어요"),
    VERSION_CONFLICT(409, "최근 검색어를 다시 확인해 주세요"),
    PRECONDITION_REQUIRED(428, "조회한 최근 검색어의 ETag를 보내 주세요"),
    KEYWORD_NOT_FOUND(404, "최근 검색어를 찾을 수 없어요"),
    COMMAND_IN_PROGRESS(409, "최근 검색어를 처리 중이에요. 같은 요청으로 다시 확인해 주세요"),
    SAVE_RESULT_UNKNOWN(503, "삭제 결과를 확인할 수 없어요. 같은 요청으로 다시 확인해 주세요"),
    STALE_CURSOR(409, "검색 조건 또는 상품·안전 정보가 바뀌었어요"),
    SEARCH_QUERY_EXPIRED(410, "검색 실행이 만료됐어요");

    private final int status;
    private final String message;
    public int status() { return status; }
    public String code() { return name(); }
    public String message() { return message; }
}

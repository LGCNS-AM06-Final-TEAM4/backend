package com.yorijori.identity.domain;

public enum WithdrawalAckStatus {
    /** 아직 시도하지 않음. identity-service의 프로필 사진 삭제에만 씁니다. */
    PENDING,
    DONE,
    FAILED
}

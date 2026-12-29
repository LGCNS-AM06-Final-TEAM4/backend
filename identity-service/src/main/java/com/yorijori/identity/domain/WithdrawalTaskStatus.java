package com.yorijori.identity.domain;

public enum WithdrawalTaskStatus {
    PENDING,
    COMPLETED,
    /** 재시도를 다 썼는데도 끝나지 않은 서비스가 있음. 나중에라도 결과가 오면 다시 계산합니다. */
    FAILED
}

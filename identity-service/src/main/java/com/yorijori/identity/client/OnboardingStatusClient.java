package com.yorijori.identity.client;

public interface OnboardingStatusClient {

    /** 완료 기록이 없으면 false입니다. 조회에 실패하면 false로 바꾸지 않고 SERVICE_UNAVAILABLE 예외를 던집니다. */
    boolean isCompleted(String userId);
}

package com.yorijori.preference.onboarding;

/** Identity 계정 존재 확인용 경계. 조회 불가 시 false 대신 예외를 전달한다. */
public interface AccountDirectory {
    boolean exists(String userId);
}

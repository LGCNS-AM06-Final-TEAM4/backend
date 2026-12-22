package com.yorijori.community.exception;

/** 다른 서비스의 장애처럼, 풀리면 처리할 수 있는 실패. 이벤트를 버리지 않고 풀릴 때까지 다시 시도한다. */
public class TemporaryFailureException extends RuntimeException {

    public TemporaryFailureException(String message, Throwable cause) {
        super(message, cause);
    }
}

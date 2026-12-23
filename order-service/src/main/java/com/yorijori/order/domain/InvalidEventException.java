package com.yorijori.order.domain;

/** 다시 시도해도 처리할 수 없는 이벤트 (필수 값 없음, 형식 오류). 격리 stream으로 보낸다. */
public class InvalidEventException extends RuntimeException {
    public InvalidEventException(String message) {
        super(message);
    }
}

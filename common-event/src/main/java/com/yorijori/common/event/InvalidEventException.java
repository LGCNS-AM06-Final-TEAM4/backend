package com.yorijori.common.event;

/** 다시 시도해도 처리할 수 없는 이벤트. 받는 쪽은 바로 격리한다. */
public class InvalidEventException extends RuntimeException {

    public InvalidEventException(String message) {
        super(message);
    }
}

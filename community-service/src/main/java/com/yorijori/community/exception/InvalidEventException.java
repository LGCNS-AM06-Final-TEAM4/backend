package com.yorijori.community.exception;

/** 다시 시도해도 처리할 수 없는 이벤트. */
public class InvalidEventException extends RuntimeException {

    public InvalidEventException(String message) {
        super(message);
    }
}

package com.yorijori.common.event;

/** 이벤트 하나를 처리한다. 끝나지 않았으면 반드시 예외를 던진다. 정상 반환은 "처리 끝"으로 보고 ACK한다. */
@FunctionalInterface
public interface EventHandler {

    void handle(EventEnvelope event);
}

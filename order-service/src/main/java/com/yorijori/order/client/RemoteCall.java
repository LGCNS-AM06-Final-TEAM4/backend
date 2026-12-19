package com.yorijori.order.client;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.OrderErrorCode;
import feign.FeignException;

import java.util.function.Supplier;

/** 다른 서비스 조회(읽기) 공통 처리. 실패·응답 없음·서킷 열림 → 1회 재시도 후 503 DEPENDENCY_UNAVAILABLE */
final class RemoteCall {

    private RemoteCall() {}

    static <T> T get(Supplier<T> call) {
        return call(call, false);
    }

    /** 조합·피드처럼 대상 1개를 찾는 조회. 404 → SOURCE_NOT_FOUND, 403 → FORBIDDEN (재시도하지 않음) */
    static <T> T getSource(Supplier<T> call) {
        return call(call, true);
    }

    private static <T> T call(Supplier<T> call, boolean source) {
        Throwable last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return call.get();
            } catch (RuntimeException e) {
                last = feignCause(e);
                if (source && last instanceof FeignException.NotFound) {
                    throw new BusinessException(OrderErrorCode.SOURCE_NOT_FOUND);
                }
                if (source && last instanceof FeignException.Forbidden) {
                    throw new BusinessException(OrderErrorCode.FORBIDDEN);
                }
            }
        }
        throw new BusinessException(OrderErrorCode.DEPENDENCY_UNAVAILABLE, null, last);
    }

    /** 서킷 브레이커가 여러 겹으로 감싼 예외 안에서 Feign 예외를 찾는다. 없으면 받은 그대로. */
    private static Throwable feignCause(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof FeignException) {
                return t;
            }
        }
        return e;
    }
}

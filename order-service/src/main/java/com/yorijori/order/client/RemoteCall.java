package com.yorijori.order.client;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.order.domain.OrderErrorCode;
import feign.FeignException;

import java.util.function.Supplier;

/**
 * 다른 서비스 조회(읽기) 공통 처리.
 * - 5xx·타임아웃·서킷 열림 → 1회 재시도 후 503 DEPENDENCY_UNAVAILABLE
 * - 4xx(요청 오류)는 다시 보내도 결과가 같으므로 재시도하지 않는다
 * - 응답은 API 공통 형식 {success, data, error}로 받아 data를 꺼낸다
 */
final class RemoteCall {

    private RemoteCall() {}

    static <T> T get(Supplier<ApiResponse<T>> call) {
        return data(call(call, false));
    }

    /** 조합·피드처럼 대상 1개를 찾는 조회. 404 → SOURCE_NOT_FOUND, 403 → FORBIDDEN (재시도하지 않음) */
    static <T> T getSource(Supplier<ApiResponse<T>> call) {
        return data(call(call, true));
    }

    /** success=false이거나 본문이 없으면 상대 서비스가 규격대로 응답하지 않은 것 → 503. */
    private static <T> T data(ApiResponse<T> body) {
        if (body == null || !body.success()) {
            throw new BusinessException(OrderErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return body.data();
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
                if (last instanceof FeignException.FeignClientException) {
                    break; // 4xx는 재시도하지 않는다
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

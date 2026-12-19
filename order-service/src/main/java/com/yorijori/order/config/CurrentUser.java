package com.yorijori.order.config;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.OrderErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 로그인 사용자 ID 결정: 사용자 ID는 문자열이다 (DDL user_id VARCHAR(64)).
 *
 * 실제 운영: 앱 → Gateway(토큰 검증) → order-service 로 올 때 Gateway가 X-User-Id 헤더를 넣는다.
 *           order-service는 본문·경로의 userId를 믿지 않고 이 헤더만 쓴다.
 *
 * 로컬 테스트(로그인 없음): 헤더가 없으면 application.yml의 auth.default-user-id 를 쓴다.
 *           로그인을 붙일 때는 그 설정을 지우면 된다. 그러면 헤더가 없을 때 401이 난다.
 */
@Component
public class CurrentUser {

    public static final String HEADER = "X-User-Id";

    /** cart_id = "cart_" + userId 가 VARCHAR(64)에 들어가야 한다. */
    private static final int MAX_LENGTH = 59;

    private final String defaultUserId;

    public CurrentUser(@Value("${auth.default-user-id:#{null}}") String defaultUserId) {
        this.defaultUserId = defaultUserId;
    }

    public String resolve(String headerUserId) {
        String id = headerUserId != null && !headerUserId.isBlank() ? headerUserId.trim() : defaultUserId;
        if (id == null || id.isBlank()) {
            throw new BusinessException(OrderErrorCode.UNAUTHORIZED);
        }
        if (id.length() > MAX_LENGTH) {
            throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, "X-User-Id가 너무 길어요.");
        }
        return id;
    }
}

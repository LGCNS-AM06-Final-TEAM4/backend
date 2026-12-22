package com.yorijori.order.config;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.repository.WithdrawalRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 탈퇴한 사용자(EVT-001 수신)의 사용자 API 요청을 막는다.
 * 탈퇴 뒤에도 이미 발급된 access token(최대 30분)으로 Gateway를 통과할 수 있고, order-service는 데이터를
 * 지우지 않고 상태로 관리하므로 여기서 401 UNAUTHORIZED로 거절한다 (앱은 로그인 화면으로 보낸다).
 * 요청 처리 중에 탈퇴가 겹치는 경우는 장바구니 잠금(CartRepository.lockCart)에서 한 번 더 막는다.
 */
@Component
public class WithdrawnUserInterceptor implements HandlerInterceptor {

    private final CurrentUser currentUser;
    private final WithdrawalRepository withdrawal;

    public WithdrawnUserInterceptor(CurrentUser currentUser, WithdrawalRepository withdrawal) {
        this.currentUser = currentUser;
        this.withdrawal = withdrawal;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String userId;
        try {
            userId = currentUser.resolve(request.getHeader(CurrentUser.HEADER));
        } catch (BusinessException e) {
            return true; // 헤더 없음·형식 오류는 컨트롤러가 같은 규칙으로 응답한다
        }
        if (withdrawal.isWithdrawn(userId)) {
            throw new BusinessException(OrderErrorCode.UNAUTHORIZED);
        }
        return true;
    }
}

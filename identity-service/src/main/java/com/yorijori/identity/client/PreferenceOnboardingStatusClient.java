package com.yorijori.identity.client;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.identity.config.InternalApiProperties;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class PreferenceOnboardingStatusClient implements OnboardingStatusClient {

    private final PreferenceApi api;
    private final InternalApiProperties properties;

    @Override
    public boolean isCompleted(String userId) {
        ApiResponse<PreferenceApi.OnboardingStatus> response;
        try {
            response = api.findOnboardingStatus(properties.apiKey(), userId);
        } catch (FeignException e) {
            // 예외 메시지에는 응답 본문이 들어 있어 상태 코드와 예외 종류만 남깁니다. 연결 실패·시간 초과는 -1입니다.
            throw unavailable("HTTP " + e.status() + ", " + e.getClass().getSimpleName());
        }
        if (response == null || !response.success() || response.data() == null
                || response.data().onboardingCompleted() == null) {
            throw unavailable("응답에 onboardingCompleted가 없음");
        }
        return response.data().onboardingCompleted();
    }

    private static BusinessException unavailable(String reason) {
        log.warn("온보딩 완료 여부 조회 실패 ({})", reason);
        return new BusinessException(CommonErrorCode.SERVICE_UNAVAILABLE, "잠시 후 다시 시도해 주세요");
    }
}

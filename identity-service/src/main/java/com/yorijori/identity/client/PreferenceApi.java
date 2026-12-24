package com.yorijori.identity.client;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;

/** preference-service 내부 API. url이 비어 있으면 Eureka에서 preference-service를 찾습니다. */
@FeignClient(name = "preference-service", url = "${clients.preference.url:}")
interface PreferenceApi {

    /** 응답 중 쓰는 필드만. 값이 빠진 응답을 미완료(false)로 읽지 않도록 boolean 대신 Boolean을 씁니다. */
    record OnboardingStatus(Boolean onboardingCompleted) {
    }

    /** API-PREF-I04 온보딩 완료 여부 조회 */
    @GetMapping("/internal/v1/users/{userId}/onboarding-status")
    ApiResponse<OnboardingStatus> findOnboardingStatus(
            @RequestHeader(ServiceRequestAuth.INTERNAL_HEADER) String internalKey, @PathVariable("userId") String userId);
}

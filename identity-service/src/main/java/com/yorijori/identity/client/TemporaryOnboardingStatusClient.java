package com.yorijori.identity.client;

import org.springframework.stereotype.Component;

// TODO preference-service의 API-PREF-I04가 구현되면 실제 호출로 바꿉니다.
// TODO [미정] 조회 실패 시 로그인 응답을 어떻게 할지 정해야 합니다. 명세상 실패를 미완료(false)로 바꾸면 안 됩니다.
@Component
public class TemporaryOnboardingStatusClient implements OnboardingStatusClient {

    @Override
    public boolean isCompleted(String userId) {
        return false;
    }
}

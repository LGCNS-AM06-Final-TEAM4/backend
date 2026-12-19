package com.yorijori.identity.service;

import com.yorijori.identity.dto.SocialLoginResponse;

/** refresh token은 응답 본문에 넣지 않고 쿠키로만 내려주므로 본문과 나눠 전달합니다. */
public record SocialLoginResult(SocialLoginResponse response, String refreshToken) {

    // record 기본 toString은 토큰을 그대로 출력하므로 가립니다.
    @Override
    public String toString() {
        return "SocialLoginResult[userId=" + response.user().userId() + "]";
    }
}

package com.yorijori.identity.client;

import com.yorijori.identity.domain.OAuthProvider;

public interface OAuthClient {

    OAuthProvider provider();

    /** 인가 코드를 소셜 서비스의 토큰으로 바꾸고 사용자 정보를 가져옵니다. */
    OAuthUserInfo fetchUser(String authorizationCode, String redirectUri);
}

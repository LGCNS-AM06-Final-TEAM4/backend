package com.yorijori.identity.client;

import com.yorijori.identity.domain.OAuthProvider;

/** name은 소셜 서비스가 주지 않으면 null일 수 있습니다. */
public record OAuthUserInfo(OAuthProvider provider, String providerSubject, String name) {
}

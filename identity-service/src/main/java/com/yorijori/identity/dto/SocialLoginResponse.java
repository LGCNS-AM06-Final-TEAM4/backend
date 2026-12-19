package com.yorijori.identity.dto;

import com.yorijori.identity.domain.UserAccount;

/** expiresIn은 access token의 남은 시간(초)입니다. */
public record SocialLoginResponse(
        String accessToken,
        long expiresIn,
        boolean isNewUser,
        boolean onboardingCompleted,
        User user
) {

    public record User(String userId, String nickname, String profileImageUrl) {

        public static User from(UserAccount account) {
            return new User(account.getUserId(), account.getNickname(), account.getProfileImageUrl());
        }
    }
}

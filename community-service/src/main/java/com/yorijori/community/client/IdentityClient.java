package com.yorijori.community.client;

import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class IdentityClient {

    private final IdentityApi api;
    private final String internalKey;

    public IdentityClient(IdentityApi api, @Value("${clients.internal-key}") String internalKey) {
        this.api = api;
        this.internalKey = internalKey;
    }

    /** 없는 사용자면 비어 있다. 조회에 실패하면 예외를 던진다. */
    public Optional<IdentityApi.UserProfile> findProfile(String userId) {
        return api.findUsers(internalKey, new IdentityApi.UserBatchRequest(List.of(userId))).data().items().stream()
                .filter(user -> userId.equals(user.userId()))
                .findFirst();
    }

    /** 프로필 사진은 없어도 화면을 보여 줄 수 있으므로, 조회에 실패하면 예외 대신 null을 돌려준다. */
    public String findProfileImageUrl(String userId) {
        try {
            return findProfile(userId).map(IdentityApi.UserProfile::profileImageUrl).orElse(null);
        } catch (RuntimeException e) {
            log.warn("프로필 사진 조회 실패, 사진 없이 응답: userId={}, 원인={}",
                    userId, NestedExceptionUtils.getMostSpecificCause(e).toString());
            return null;
        }
    }
}

package com.yorijori.community.client;

import com.yorijori.common.response.ApiResponse;
import java.util.List;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

/** identity-service 내부 API. url이 비어 있으면 Eureka에서 identity-service를 찾는다. */
@FeignClient(name = "identity-service", url = "${clients.identity.url:}")
public interface IdentityApi {

    record UserBatchRequest(List<String> userIds) {
    }

    /** 응답 중 쓰는 필드만. */
    record UserBatch(List<UserProfile> items) {
    }

    record UserProfile(String userId, String nickname, String profileImageUrl) {
    }

    /** API-ID-I01 사용자 프로필 일괄 조회 */
    @PostMapping("/internal/v1/users/batch")
    ApiResponse<UserBatch> findUsers(@RequestHeader("X-Internal-Key") String internalKey,
                                     @RequestBody UserBatchRequest request);
}

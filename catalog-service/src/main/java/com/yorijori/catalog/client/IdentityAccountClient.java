package com.yorijori.catalog.client;

import com.yorijori.catalog.exception.SearchErrorCode;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class IdentityAccountClient {
    private final String url;
    private final ServiceRequestAuth auth;
    private final RestClient client;

    @Autowired
    public IdentityAccountClient(@Value("${catalog.search.identity-url:}") String url, ServiceRequestAuth auth) {
        this(url, auth, SearchHttpClient.create());
    }

    IdentityAccountClient(String url, ServiceRequestAuth auth, RestClient client) {
        this.url = url;
        this.auth = auth;
        this.client = client;
    }

    private record Lifecycle(String userId, String lifecycleKey, String status) {}

    // 재가입은 새 ID를 발급한다. JWT만으로 현재 탈퇴 여부를 추정하지 않는다.
    public void requireActive(String userId) {
        ApiResponse<Lifecycle> response;
        try {
            response = client.get()
                    .uri(SearchHttpClient.base(url) + "/internal/v1/users/{userId}/lifecycle", userId)
                    .headers(auth::setInternalKey)
                    .retrieve().body(new ParameterizedTypeReference<ApiResponse<Lifecycle>>() {});
        } catch (RuntimeException e) {
            throw new BusinessException(SearchErrorCode.SEARCH_HISTORY_NOT_READY);
        }
        Lifecycle data = response != null && response.success() ? response.data() : null;
        if (data == null || !userId.equals(data.userId()) || !userId.equals(data.lifecycleKey())) {
            throw new BusinessException(SearchErrorCode.SEARCH_HISTORY_NOT_READY);
        }
        if ("WITHDRAWN".equals(data.status())) {
            throw new BusinessException(SearchErrorCode.ACCOUNT_BLOCKED);
        }
        if (!"ACTIVE".equals(data.status())) {
            throw new BusinessException(SearchErrorCode.SEARCH_HISTORY_NOT_READY);
        }
    }
}

package com.yorijori.catalog.client;

import com.yorijori.catalog.config.SearchProperties;
import com.yorijori.catalog.exception.SearchErrorCode;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.response.ApiResponse;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.beans.factory.annotation.Autowired;
import com.yorijori.common.security.ServiceRequestAuth;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class PreferenceSearchSafetyClient implements SearchSafetyProvider {
    private final SearchProperties properties;
    private final RestClient client;
    private final ServiceRequestAuth auth;

    @Autowired
    public PreferenceSearchSafetyClient(SearchProperties properties, ServiceRequestAuth auth) {
        this(properties, auth, SearchHttpClient.create());
    }

    PreferenceSearchSafetyClient(SearchProperties properties, ServiceRequestAuth auth, RestClient client) {
        this.auth = auth;
        this.properties = properties;
        this.client = client;
    }

    @Override
    public Context current(String userId) {
        try {
            ApiResponse<Context> response = client.get()
                    .uri(SearchHttpClient.base(properties.preferenceUrl()) + "/internal/v1/users/{userId}/allergens", userId)
                    .headers(auth::setInternalKey)
                    .retrieve().body(new ParameterizedTypeReference<ApiResponse<Context>>() {});
            if (response == null || !response.success() || response.data() == null) {
                throw new BusinessException(SearchErrorCode.SAFETY_CONTEXT_NOT_READY);
            }
            return response.data();
        } catch (RuntimeException e) {
            // 공급자 응답 원문·사용자 안전 입력·인증 헤더를 예외에 복제하지 않는다.
            throw new BusinessException(SearchErrorCode.SAFETY_CONTEXT_NOT_READY);
        }
    }
}

package com.yorijori.catalog.client;

import com.yorijori.catalog.config.SearchProperties;
import com.yorijori.catalog.exception.SearchErrorCode;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.response.ApiResponse;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class PreferenceSearchSafetyClient implements SearchSafetyProvider {
    private final SearchProperties properties;
    private final RestClient client;

    @Autowired
    public PreferenceSearchSafetyClient(SearchProperties properties) {
        this(properties, createClient());
    }

    PreferenceSearchSafetyClient(SearchProperties properties, RestClient client) {
        this.properties = properties;
        this.client = client;
    }

    private static RestClient createClient() {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build());
        factory.setReadTimeout(Duration.ofSeconds(3));
        return RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public Context current(String userId) {
        // 미확인 내부 인증을 임의로 활성화하지 않는다. 배포 시 공급자와 URL·Authorization을 검증한다.
        if (properties.preferenceUrl() == null || properties.preferenceUrl().isBlank()
                || properties.preferenceAuthorization() == null || properties.preferenceAuthorization().isBlank()) {
            throw new BusinessException(SearchErrorCode.SAFETY_CONTEXT_NOT_READY);
        }
        try {
            URI base = URI.create(properties.preferenceUrl());
            if (!("https".equals(base.getScheme()) || "http".equals(base.getScheme())) || base.getHost() == null || base.getUserInfo() != null
                    || base.getQuery() != null || base.getFragment() != null) {
                throw new IllegalArgumentException("invalid preference URL");
            }
            ApiResponse<Context> response = client.get()
                    .uri(properties.preferenceUrl().replaceAll("/$", "") + "/internal/v1/users/{userId}/allergens", userId)
                    .header(HttpHeaders.AUTHORIZATION, properties.preferenceAuthorization())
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

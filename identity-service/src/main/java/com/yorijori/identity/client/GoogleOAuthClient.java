package com.yorijori.identity.client;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.identity.config.AuthProperties;
import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.exception.AuthErrorCode;
import java.net.http.HttpClient;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Slf4j
@Component
public class GoogleOAuthClient implements OAuthClient {

    private final AuthProperties.Google google;
    private final RestClient restClient;

    @Autowired
    public GoogleOAuthClient(AuthProperties properties) {
        this(properties, RestClient.builder().requestFactory(requestFactory()));
    }

    GoogleOAuthClient(AuthProperties properties, RestClient.Builder builder) {
        this.google = properties.google();
        this.restClient = builder.build();
    }

    @Override
    public OAuthProvider provider() {
        return OAuthProvider.GOOGLE;
    }

    @Override
    public OAuthUserInfo fetchUser(String authorizationCode, String redirectUri) {
        if (!StringUtils.hasText(google.clientId()) || !StringUtils.hasText(google.clientSecret())) {
            log.error("GOOGLE_CLIENT_ID 또는 GOOGLE_CLIENT_SECRET 환경변수가 없습니다.");
            throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
        }
        try {
            UserInfoResponse user = requestUserInfo(exchangeToken(authorizationCode, redirectUri));
            return new OAuthUserInfo(OAuthProvider.GOOGLE, user.sub(), user.name());
        } catch (RestClientResponseException e) {
            // 구글 에러 본문에는 error, error_description만 있습니다. code·secret·토큰은 로그에 남기지 않습니다.
            log.warn("구글 로그인 실패: status={}, body={}", e.getStatusCode(), e.getResponseBodyAsString());
            throw new BusinessException(AuthErrorCode.OAUTH_FAILED);
        } catch (RestClientException e) {
            log.warn("구글 로그인 호출 실패: {}", e.getMessage());
            throw new BusinessException(AuthErrorCode.OAUTH_FAILED);
        }
    }

    private String exchangeToken(String authorizationCode, String redirectUri) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "authorization_code");
        form.add("code", authorizationCode);
        form.add("client_id", google.clientId());
        form.add("client_secret", google.clientSecret());
        form.add("redirect_uri", redirectUri);

        TokenResponse token = restClient.post()
                .uri(google.tokenUri())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(TokenResponse.class);
        if (token == null || !StringUtils.hasText(token.accessToken())) {
            log.warn("구글 토큰 응답에 access_token이 없습니다.");
            throw new BusinessException(AuthErrorCode.OAUTH_FAILED);
        }
        return token.accessToken();
    }

    private UserInfoResponse requestUserInfo(String accessToken) {
        UserInfoResponse user = restClient.get()
                .uri(google.userInfoUri())
                .headers(headers -> headers.setBearerAuth(accessToken))
                .retrieve()
                .body(UserInfoResponse.class);
        if (user == null || !StringUtils.hasText(user.sub())) {
            log.warn("구글 사용자 응답에 sub가 없습니다.");
            throw new BusinessException(AuthErrorCode.OAUTH_FAILED);
        }
        return user;
    }

    private static JdkClientHttpRequestFactory requestFactory() {
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(5));
        return factory;
    }

    private record TokenResponse(@JsonProperty("access_token") String accessToken) {
    }

    private record UserInfoResponse(String sub, String name) {
    }
}

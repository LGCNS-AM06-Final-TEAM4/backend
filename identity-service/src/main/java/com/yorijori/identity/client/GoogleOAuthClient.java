package com.yorijori.identity.client;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.identity.config.AuthProperties;
import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.exception.AuthErrorCode;
import java.net.http.HttpClient;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
    private final String clientId;
    private final String clientSecret;
    private final RestClient restClient;

    @Autowired
    public GoogleOAuthClient(AuthProperties properties,
            @Value("${identity.auth.google.client-id}") String clientId,
            @Value("${identity.auth.google.client-secret}") String clientSecret) {
        this(properties.google(), clientId, clientSecret, RestClient.builder().requestFactory(requestFactory()));
    }

    GoogleOAuthClient(AuthProperties.Google google, String clientId, String clientSecret, RestClient.Builder builder) {
        if (!StringUtils.hasText(clientId)) {
            throw new IllegalStateException("GOOGLE_CLIENT_ID가 필요합니다.");
        }
        if (!StringUtils.hasText(clientSecret)) {
            throw new IllegalStateException("GOOGLE_CLIENT_SECRET이 필요합니다.");
        }
        this.google = google;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.restClient = builder.build();
    }

    @Override
    public OAuthProvider provider() {
        return OAuthProvider.GOOGLE;
    }

    @Override
    public OAuthUserInfo fetchUser(String authorizationCode, String redirectUri) {
        try {
            UserInfoResponse user = requestUserInfo(exchangeToken(authorizationCode, redirectUri));
            return new OAuthUserInfo(OAuthProvider.GOOGLE, user.sub(), user.name());
        } catch (RestClientResponseException e) {
            log.warn("구글 로그인 실패 (HTTP {})", e.getStatusCode().value());
            throw new BusinessException(AuthErrorCode.OAUTH_FAILED);
        } catch (RestClientException e) {
            log.warn("구글 로그인 호출 실패 ({})", e.getClass().getSimpleName());
            throw new BusinessException(AuthErrorCode.OAUTH_FAILED);
        }
    }

    private String exchangeToken(String authorizationCode, String redirectUri) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "authorization_code");
        form.add("code", authorizationCode);
        form.add("client_id", clientId);
        form.add("client_secret", clientSecret);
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

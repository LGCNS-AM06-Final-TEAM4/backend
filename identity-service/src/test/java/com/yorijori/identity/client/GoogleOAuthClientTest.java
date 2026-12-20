package com.yorijori.identity.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.identity.config.AuthProperties;
import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.exception.AuthErrorCode;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class GoogleOAuthClientTest {

    private static final String TOKEN_URI = "https://google.test/token";
    private static final String USER_INFO_URI = "https://google.test/userinfo";
    private static final String REDIRECT_URI = "http://localhost:5173/callback";

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final GoogleOAuthClient client = client("test-id");

    @Test
    void exchangesCodeAndReadsUser() {
        server.expect(requestTo(TOKEN_URI))
                .andExpect(content().formDataContains(Map.of(
                        "grant_type", "authorization_code",
                        "code", "4/abc",
                        "client_id", "test-id",
                        "client_secret", "test-secret",
                        "redirect_uri", REDIRECT_URI)))
                .andRespond(withSuccess("{\"access_token\":\"g-token\",\"expires_in\":3599}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(USER_INFO_URI))
                .andExpect(header("Authorization", "Bearer g-token"))
                .andRespond(withSuccess("{\"sub\":\"123\",\"name\":\"홍길동\",\"picture\":\"x\"}",
                        MediaType.APPLICATION_JSON));

        assertThat(client.fetchUser("4/abc", REDIRECT_URI))
                .isEqualTo(new OAuthUserInfo(OAuthProvider.GOOGLE, "123", "홍길동"));
        server.verify();
    }

    @Test
    void googleErrorBecomesOAuthFailed() {
        server.expect(requestTo(TOKEN_URI))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON).body("{\"error\":\"invalid_grant\"}"));

        assertThatThrownBy(() -> client.fetchUser("used", REDIRECT_URI))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(AuthErrorCode.OAUTH_FAILED));
    }

    @Test
    void missingClientIdIsServerError() {
        assertThatThrownBy(() -> client("").fetchUser("code", REDIRECT_URI))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.INTERNAL_SERVER_ERROR));
    }

    private GoogleOAuthClient client(String clientId) {
        return new GoogleOAuthClient(new AuthProperties(
                new AuthProperties.Google(clientId, "test-secret", TOKEN_URI, USER_INFO_URI), null, null), builder);
    }
}

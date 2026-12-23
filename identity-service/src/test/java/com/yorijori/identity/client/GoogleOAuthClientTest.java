package com.yorijori.identity.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.identity.config.AuthProperties;
import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.exception.AuthErrorCode;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.RestClient;

@ExtendWith(OutputCaptureExtension.class)
class GoogleOAuthClientTest {

    private static final String TOKEN_URI = "https://google.test/token";
    private static final String USER_INFO_URI = "https://google.test/userinfo";
    private static final String REDIRECT_URI = "http://localhost:5173/callback";

    private final String clientSecret = UUID.randomUUID().toString();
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
                        "client_secret", clientSecret,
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
    void googleErrorBecomesOAuthFailed(CapturedOutput output) {
        String responseDetails = UUID.randomUUID().toString();
        server.expect(requestTo(TOKEN_URI))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON).body("{\"error_description\":\"" + responseDetails + "\"}"));

        assertThatThrownBy(() -> client.fetchUser("used", REDIRECT_URI))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(AuthErrorCode.OAUTH_FAILED));
        assertThat(output.getAll()).contains("HTTP 400").doesNotContain(responseDetails);
    }

    @Test
    void tokenExchangeFailuresBecomeOAuthFailedWithoutAskingUserInfo() {
        List<ResponseCreator> failures = List.of(
                withStatus(HttpStatus.UNAUTHORIZED),
                withStatus(HttpStatus.SERVICE_UNAVAILABLE),
                withException(new SocketTimeoutException("read timed out")),
                withSuccess("{}", MediaType.APPLICATION_JSON),
                withSuccess("{\"access_token\":\" \"}", MediaType.APPLICATION_JSON),
                withSuccess("{", MediaType.APPLICATION_JSON),
                withSuccess("<html></html>", MediaType.TEXT_HTML));
        for (ResponseCreator failure : failures) {
            server.reset();
            // userinfo는 기대하지 않은 요청이라 부르면 실패한다
            server.expect(requestTo(TOKEN_URI)).andRespond(failure);
            expectOAuthFailed();
            server.verify();
        }
    }

    @Test
    void userInfoFailuresBecomeOAuthFailed() {
        List<ResponseCreator> failures = List.of(
                withStatus(HttpStatus.UNAUTHORIZED),
                withStatus(HttpStatus.INTERNAL_SERVER_ERROR),
                withException(new SocketTimeoutException("read timed out")),
                withSuccess("{\"name\":\"홍길동\"}", MediaType.APPLICATION_JSON),
                withSuccess("{\"sub\":\"\"}", MediaType.APPLICATION_JSON),
                withSuccess("{", MediaType.APPLICATION_JSON));
        for (ResponseCreator failure : failures) {
            server.reset();
            server.expect(requestTo(TOKEN_URI))
                    .andRespond(withSuccess("{\"access_token\":\"g-token\"}", MediaType.APPLICATION_JSON));
            server.expect(requestTo(USER_INFO_URI)).andRespond(failure);
            expectOAuthFailed();
            server.verify();
        }
    }

    @Test
    void missingGoogleCredentialsFailWhenClientIsCreated() {
        assertThatThrownBy(() -> client(" "))
                .hasMessage("GOOGLE_CLIENT_ID가 필요합니다.");
        assertThatThrownBy(() -> new GoogleOAuthClient(
                new AuthProperties.Google(TOKEN_URI, USER_INFO_URI), "test-id", "", builder))
                .hasMessage("GOOGLE_CLIENT_SECRET이 필요합니다.");
    }

    private void expectOAuthFailed() {
        assertThatThrownBy(() -> client.fetchUser("4/abc", REDIRECT_URI))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(AuthErrorCode.OAUTH_FAILED));
    }

    private GoogleOAuthClient client(String clientId) {
        return new GoogleOAuthClient(
                new AuthProperties.Google(TOKEN_URI, USER_INFO_URI), clientId, clientSecret, builder);
    }
}

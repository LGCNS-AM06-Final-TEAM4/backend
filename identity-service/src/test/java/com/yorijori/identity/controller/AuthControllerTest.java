package com.yorijori.identity.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.security.TestJwtProperties;
import com.yorijori.identity.client.GoogleOAuthClient;
import com.yorijori.identity.client.OAuthUserInfo;
import com.yorijori.identity.domain.AuthSession;
import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.domain.UserStatus;
import com.yorijori.identity.exception.AuthErrorCode;
import com.yorijori.identity.repository.AuthSessionRepository;
import com.yorijori.identity.repository.SocialAccountRepository;
import com.yorijori.identity.repository.UserAccountRepository;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncodingException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest(properties = "spring.cloud.config.enabled=false")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class AuthControllerTest extends TestJwtProperties {

    private static final String BODY = "{\"authorizationCode\":\"code\",\"redirectUri\":\"http://localhost:5173/cb\"}";

    @MockitoSpyBean
    private JwtEncoder jwtEncoder;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private UserAccountRepository users;
    @Autowired
    private SocialAccountRepository socialAccounts;
    @Autowired
    private AuthSessionRepository sessions;
    @Autowired
    private SecretKey jwtSecretKey;
    @MockitoBean
    private GoogleOAuthClient google;

    @BeforeEach
    void setUp() {
        sessions.deleteAll();
        socialAccounts.deleteAll();
        users.deleteAll();
        given(google.provider()).willReturn(OAuthProvider.GOOGLE);
        givenGoogleUser("sub-1", "홍길동");
    }

    @Test
    void firstLoginRegistersAndSecondLoginKeepsUser() throws Exception {
        var response = login("GOOGLE", BODY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.error").value(nullValue()))
                .andExpect(jsonPath("$.data.isNewUser").value(true))
                .andExpect(jsonPath("$.data.onboardingCompleted").value(false))
                .andExpect(jsonPath("$.data.expiresIn").value(1800))
                .andExpect(jsonPath("$.data.user.nickname").value("홍길동"))
                .andReturn().getResponse();

        // access token의 sub는 사용자 ID이고 Gateway와 같은 키로 검증된다
        String accessToken = JsonPath.read(response.getContentAsString(), "$.data.accessToken");
        assertThat(NimbusJwtDecoder.withSecretKey(jwtSecretKey).build().decode(accessToken).getSubject())
                .isEqualTo(users.findAll().get(0).getUserId());

        givenGoogleUser("sub-1", "바뀐이름");
        login("GOOGLE", BODY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isNewUser").value(false))
                .andExpect(jsonPath("$.data.user.nickname").value("홍길동"));
        assertThat(users.count()).isEqualTo(1);
        assertThat(sessions.count()).isEqualTo(2);
    }

    @Test
    void refreshTokenIsSentOnlyAsCookieAndStoredAsHash() throws Exception {
        var response = login("GOOGLE", BODY)
                .andExpect(jsonPath("$.data.refreshToken").doesNotExist())
                .andReturn().getResponse();

        assertThat(response.getHeader(HttpHeaders.SET_COOKIE))
                .contains("HttpOnly", "Secure", "SameSite=Strict", "Path=/api/v1/auth", "Max-Age=1209600");
        String refreshToken = response.getCookie("refresh_token").getValue();
        assertThat(refreshToken).isNotBlank();
        assertThat(response.getContentAsString()).doesNotContain(refreshToken);
        assertThat(sessions.findAll()).singleElement()
                .satisfies(s -> assertThat(s.getRefreshTokenHash()).hasSize(64).isNotEqualTo(refreshToken));
    }

    @Test
    void sameNameGetsNumberSuffix() throws Exception {
        login("GOOGLE", BODY).andExpect(status().isOk());
        givenGoogleUser("sub-2", "홍길동");
        login("GOOGLE", BODY)
                .andExpect(jsonPath("$.data.isNewUser").value(true))
                .andExpect(jsonPath("$.data.user.nickname").value(matchesPattern("홍길동\\d{4}")));
    }

    @Test
    void concurrentFirstLoginsCreateOneUser() throws Exception {
        int threads = 4;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        given(google.fetchUser(anyString(), any())).willAnswer(invocation -> {
            barrier.await();
            return new OAuthUserInfo(OAuthProvider.GOOGLE, "sub-1", "홍길동");
        });
        Callable<Integer> task = () -> login("GOOGLE", BODY).andReturn().getResponse().getStatus();
        var executor = Executors.newFixedThreadPool(threads);
        try {
            var futures = executor.invokeAll(IntStream.range(0, threads).mapToObj(i -> task).toList());
            for (var future : futures) {
                assertThat(future.get()).isEqualTo(200);
            }
        } finally {
            executor.shutdownNow();
        }
        assertThat(users.count()).isEqualTo(1);
        assertThat(sessions.count()).isEqualTo(threads);
    }

    @Test
    void withdrawnUserCannotLogin() throws Exception {
        login("GOOGLE", BODY).andExpect(status().isOk());
        var user = users.findAll().get(0);
        ReflectionTestUtils.setField(user, "status", UserStatus.WITHDRAWN);
        users.save(user);

        login("GOOGLE", BODY).andExpect(status().isUnauthorized());
        assertThat(sessions.count()).isEqualTo(1);
    }

    @Test
    void refreshIssuesNewTokensAndInvalidatesOldRefreshToken() throws Exception {
        String oldToken = loginAndGetRefreshToken();

        var response = refresh(oldToken)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.error").value(nullValue()))
                .andExpect(jsonPath("$.data.expiresIn").value(1800))
                .andExpect(jsonPath("$.data.refreshToken").doesNotExist())
                .andReturn().getResponse();

        String accessToken = JsonPath.read(response.getContentAsString(), "$.data.accessToken");
        assertThat(NimbusJwtDecoder.withSecretKey(jwtSecretKey).build().decode(accessToken).getSubject())
                .isEqualTo(users.findAll().get(0).getUserId());
        assertThat(response.getHeader(HttpHeaders.SET_COOKIE))
                .contains("HttpOnly", "Secure", "SameSite=Strict", "Path=/api/v1/auth", "Max-Age=1209600");
        String newToken = response.getCookie("refresh_token").getValue();
        assertThat(newToken).isNotBlank().isNotEqualTo(oldToken);
        assertThat(response.getContentAsString()).doesNotContain(newToken);

        expectInvalidRefreshToken(refresh(oldToken));
        refresh(newToken).andExpect(status().isOk());
    }

    @Test
    void refreshRejectsMissingOrUnknownToken() throws Exception {
        expectInvalidRefreshToken(mockMvc.perform(post("/api/v1/auth/token/refresh")));
        expectInvalidRefreshToken(refresh(""));
        expectInvalidRefreshToken(refresh("forged-token"));
    }

    @Test
    void refreshRejectsExpiredSession() throws Exception {
        String token = loginAndGetRefreshToken();
        updateOnlySession("expiresAt", Instant.now().minusSeconds(1));

        expectInvalidRefreshToken(refresh(token));
        assertThat(sessions.count()).isEqualTo(1);
    }

    @Test
    void refreshRejectsRevokedSession() throws Exception {
        String token = loginAndGetRefreshToken();
        updateOnlySession("revokedAt", Instant.now().minusSeconds(1));

        expectInvalidRefreshToken(refresh(token));
        assertThat(sessions.count()).isEqualTo(1);
    }

    @Test
    void refreshRejectsWithdrawnUser() throws Exception {
        String token = loginAndGetRefreshToken();
        var user = users.findAll().get(0);
        ReflectionTestUtils.setField(user, "status", UserStatus.WITHDRAWN);
        users.save(user);

        expectInvalidRefreshToken(refresh(token));
        assertThat(sessions.count()).isEqualTo(1);
    }

    @Test
    void errorsFollowSpec() throws Exception {
        login("NAVER", BODY).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.data").value(nullValue()))
                .andExpect(jsonPath("$.error.code").value("UNSUPPORTED_PROVIDER"))
                .andExpect(jsonPath("$.error.message").isNotEmpty());
        login("GOOGLE", "{\"redirectUri\":\"x\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

        given(google.fetchUser(anyString(), anyString()))
                .willThrow(new BusinessException(AuthErrorCode.OAUTH_FAILED));
        login("GOOGLE", BODY).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("OAUTH_FAILED"));
        assertThat(users.count()).isZero();
    }

    @Test
    void protectedPathNeedsUserIdHeaderFromGateway() throws Exception {
        // 서비스는 JWT를 검증하지 않으므로 Authorization 헤더만으로는 통과하지 못한다
        mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer token"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""
                        {"success":false,"data":null,"error":{"code":"%s","message":"%s"}}
                        """.formatted(CommonErrorCode.UNAUTHORIZED.code(), CommonErrorCode.UNAUTHORIZED.message()), JsonCompareMode.STRICT));
        mockMvc.perform(get("/api/v1/users/me").header("X-User-Id", " "))
                .andExpect(status().isUnauthorized());

        // 아직 컨트롤러가 없어 404
        mockMvc.perform(get("/api/v1/users/me").header("X-User-Id", "user-1"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("ENDPOINT_NOT_FOUND"));
    }

    @Test
    void unexpectedErrorUsesCommonFormatWithoutDetails(CapturedOutput output) throws Exception {
        given(google.fetchUser(anyString(), anyString())).willThrow(new IllegalStateException("db password"));
        login("GOOGLE", BODY).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"))
                .andExpect(content().string(not(containsString("db password"))));
        // 일반 예외는 원인을 찾을 수 있게 스택 트레이스를 남긴다 (응답 본문에는 메시지를 내보내지 않는다)
        assertThat(output.getAll()).contains("처리하지 못한 예외")
                .contains("java.lang.IllegalStateException: db password")
                .contains("at com.yorijori.identity.");
    }

    @Test
    void tokenSigningFailureUsesCommonFormat() throws Exception {
        given(google.fetchUser(anyString(), anyString()))
                .willReturn(new OAuthUserInfo(OAuthProvider.GOOGLE, "signing-failure", "홍길동"));
        willThrow(new JwtEncodingException("signing key detail")).given(jwtEncoder).encode(any());

        login("GOOGLE", BODY).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"))
                .andExpect(content().string(not(containsString("signing key detail"))));
    }

    @Test
    void wrongMethodAndContentTypeUseCommonFormat() throws Exception {
        mockMvc.perform(get("/api/v1/auth/oauth/GOOGLE/login").header("X-User-Id", "user-1"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("METHOD_NOT_ALLOWED"));
        mockMvc.perform(post("/api/v1/auth/oauth/GOOGLE/login").contentType(MediaType.TEXT_PLAIN).content(BODY))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("UNSUPPORTED_MEDIA_TYPE"));
    }

    private String loginAndGetRefreshToken() throws Exception {
        return login("GOOGLE", BODY).andExpect(status().isOk())
                .andReturn().getResponse().getCookie("refresh_token").getValue();
    }

    private ResultActions refresh(String refreshToken) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/token/refresh").cookie(new Cookie("refresh_token", refreshToken)));
    }

    private void expectInvalidRefreshToken(ResultActions result) throws Exception {
        result.andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.data").value(nullValue()))
                .andExpect(jsonPath("$.error.code").value("INVALID_REFRESH_TOKEN"))
                .andExpect(jsonPath("$.error.message").isNotEmpty());
    }

    private void updateOnlySession(String field, Instant value) {
        AuthSession session = sessions.findAll().get(0);
        ReflectionTestUtils.setField(session, field, value);
        sessions.save(session);
    }

    private void givenGoogleUser(String subject, String name) {
        given(google.fetchUser(anyString(), anyString()))
                .willReturn(new OAuthUserInfo(OAuthProvider.GOOGLE, subject, name));
    }

    private ResultActions login(String provider, String body) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/oauth/{provider}/login", provider)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }
}

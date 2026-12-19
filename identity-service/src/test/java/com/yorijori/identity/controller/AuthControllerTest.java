package com.yorijori.identity.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.identity.client.GoogleOAuthClient;
import com.yorijori.identity.client.OAuthUserInfo;
import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.domain.UserStatus;
import com.yorijori.identity.exception.AuthErrorCode;
import com.yorijori.identity.repository.AuthSessionRepository;
import com.yorijori.identity.repository.SocialAccountRepository;
import com.yorijori.identity.repository.UserAccountRepository;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthControllerTest {

    private static final String BODY = "{\"authorizationCode\":\"code\",\"redirectUri\":\"http://localhost:5173/cb\"}";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private UserAccountRepository users;
    @Autowired
    private SocialAccountRepository socialAccounts;
    @Autowired
    private AuthSessionRepository sessions;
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
        String json = login("GOOGLE", BODY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isNewUser").value(true))
                .andExpect(jsonPath("$.onboardingCompleted").value(false))
                .andExpect(jsonPath("$.expiresIn").isNumber())
                .andExpect(jsonPath("$.user.nickname").value("홍길동"))
                .andReturn().getResponse().getContentAsString();

        // refresh token은 원문이 아니라 해시로 저장
        String refreshToken = JsonPath.read(json, "$.refreshToken");
        assertThat(sessions.findAll()).singleElement()
                .satisfies(s -> assertThat(s.getRefreshTokenHash()).hasSize(64).isNotEqualTo(refreshToken));

        // 발급한 access token은 인증을 통과한다(아직 컨트롤러가 없어 404)
        mockMvc.perform(get("/api/v1/users/me")
                        .header("Authorization", "Bearer " + JsonPath.<String>read(json, "$.accessToken")))
                .andExpect(status().isNotFound());

        givenGoogleUser("sub-1", "바뀐이름");
        login("GOOGLE", BODY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isNewUser").value(false))
                .andExpect(jsonPath("$.user.nickname").value("홍길동"));
        assertThat(users.count()).isEqualTo(1);
        assertThat(sessions.count()).isEqualTo(2);
    }

    @Test
    void sameNameGetsNumberSuffix() throws Exception {
        login("GOOGLE", BODY).andExpect(status().isOk());
        givenGoogleUser("sub-2", "홍길동");
        login("GOOGLE", BODY)
                .andExpect(jsonPath("$.isNewUser").value(true))
                .andExpect(jsonPath("$.user.nickname").value(matchesPattern("홍길동\\d{4}")));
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
    void errorsFollowSpec() throws Exception {
        login("NAVER", BODY).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_PROVIDER"));
        login("GOOGLE", "{\"redirectUri\":\"x\"}").andExpect(status().isBadRequest());

        given(google.fetchUser(anyString(), anyString()))
                .willThrow(new BusinessException(AuthErrorCode.OAUTH_FAILED));
        login("GOOGLE", BODY).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("OAUTH_FAILED"));
        assertThat(users.count()).isZero();
    }

    @Test
    void protectedPathNeedsValidToken() throws Exception {
        mockMvc.perform(get("/api/v1/users/me")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer bad"))
                .andExpect(status().isUnauthorized());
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

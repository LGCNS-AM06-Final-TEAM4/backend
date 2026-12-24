package com.yorijori.identity.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yorijori.common.security.TestJwtProperties;
import com.yorijori.identity.client.GoogleOAuthClient;
import com.yorijori.identity.client.OAuthUserInfo;
import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.repository.AuthSessionRepository;
import com.yorijori.identity.repository.SocialAccountRepository;
import com.yorijori.identity.repository.UserAccountRepository;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** 가짜 preference-service를 띄워 API-PREF-I04를 실제 HTTP로 부르는지, 조회 결과가 로그인에 맞게 반영되는지 확인합니다. */
@SpringBootTest(properties = {
        "INTERNAL_API_KEY=" + LoginOnboardingStatusTest.INTERNAL_KEY,
        "spring.cloud.openfeign.client.config.default.read-timeout=300"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class LoginOnboardingStatusTest extends TestJwtProperties {

    static final String INTERNAL_KEY = "test-only-internal-key";
    private static final String COMPLETED =
            "{\"success\":true,\"data\":{\"onboardingCompleted\":true,\"completedAt\":\"2026-12-23T00:00:00Z\"},\"error\":null}";
    private static final String NOT_COMPLETED =
            "{\"success\":true,\"data\":{\"onboardingCompleted\":false,\"completedAt\":null},\"error\":null}";

    /** "메서드 경로 내부키" */
    private static final List<String> REQUESTS = new CopyOnWriteArrayList<>();
    private static final HttpServer PREFERENCE = startPreference();
    private static volatile int responseStatus;
    private static volatile String responseBody;
    private static volatile long delayMillis;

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

    @DynamicPropertySource
    static void preferenceUrl(DynamicPropertyRegistry registry) {
        registry.add("PREFERENCE_SERVICE_URI", () -> "http://localhost:" + PREFERENCE.getAddress().getPort());
    }

    @AfterAll
    static void stopPreference() {
        PREFERENCE.stop(0);
    }

    @BeforeEach
    void setUp() {
        sessions.deleteAll();
        socialAccounts.deleteAll();
        users.deleteAll();
        given(google.provider()).willReturn(OAuthProvider.GOOGLE);
        given(google.fetchUser(anyString(), anyString()))
                .willReturn(new OAuthUserInfo(OAuthProvider.GOOGLE, "sub-1", "홍길동"));
        REQUESTS.clear();
        preferenceReturns(200, NOT_COMPLETED);
    }

    @Test
    void existingUserGetsStatusFromPreferenceService() throws Exception {
        login().andExpect(status().isOk());
        String userId = users.findAll().get(0).getUserId();
        REQUESTS.clear();

        preferenceReturns(200, COMPLETED);
        login().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isNewUser").value(false))
                .andExpect(jsonPath("$.data.onboardingCompleted").value(true));
        assertThat(REQUESTS).containsExactly(
                "GET /internal/v1/users/" + userId + "/onboarding-status " + INTERNAL_KEY);

        preferenceReturns(200, NOT_COMPLETED);
        login().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.onboardingCompleted").value(false));
    }

    // 방금 만든 회원은 온보딩 기록이 있을 수 없다. 명세의 503도 기존 회원의 조회 실패에만 해당한다
    @Test
    void newUserIsNotCompletedWithoutAskingPreferenceService() throws Exception {
        preferenceReturns(503, "{}");

        login().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isNewUser").value(true))
                .andExpect(jsonPath("$.data.onboardingCompleted").value(false));
        assertThat(REQUESTS).isEmpty();
    }

    // 조회 실패를 미완료(false)로 바꾸면 온보딩을 마친 회원이 온보딩을 다시 하게 된다
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "503 | {\"success\":false,\"data\":null,\"error\":{\"code\":\"PROFILE_READ_UNAVAILABLE\",\"message\":\"x\"}}",
            "401 | {\"success\":false,\"data\":null,\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"x\"}}",
            "404 | {\"success\":false,\"data\":null,\"error\":{\"code\":\"USER_NOT_FOUND\",\"message\":\"x\"}}",
            "500 | oops",
            "200 | {",
            "200 | {}",
            "200 | {\"success\":true,\"data\":{},\"error\":null}",
            "200 | {\"success\":true,\"data\":{\"onboardingCompleted\":null},\"error\":null}",
            "200 | {\"success\":false,\"data\":{\"onboardingCompleted\":true},\"error\":null}"})
    void failedLookupFailsLoginWithoutIssuingTokens(int status, String body) throws Exception {
        login().andExpect(status().isOk());

        preferenceReturns(status, body);
        expectUnavailable(login());

        assertThat(users.count()).isEqualTo(1);
        assertThat(sessions.count()).isEqualTo(1);
    }

    @Test
    void slowPreferenceServiceFailsLogin() throws Exception {
        login().andExpect(status().isOk());

        delayMillis = 1000;
        expectUnavailable(login());
        assertThat(sessions.count()).isEqualTo(1);
    }

    @Test
    void lookupFailureLogsCauseWithoutKeyOrResponseBody(CapturedOutput output) throws Exception {
        login().andExpect(status().isOk());

        preferenceReturns(401, "response-detail");
        expectUnavailable(login());

        assertThat(output.getAll()).contains("온보딩 완료 여부 조회 실패", "HTTP 401");
        assertThat(output.getAll().contains(INTERNAL_KEY)).isFalse();
        assertThat(output.getAll()).doesNotContain("response-detail");
    }

    private static void expectUnavailable(ResultActions result) throws Exception {
        result.andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.data").value(nullValue()))
                .andExpect(jsonPath("$.error.code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.error.message").value("잠시 후 다시 시도해 주세요"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    private ResultActions login() throws Exception {
        return mockMvc.perform(post("/api/v1/auth/oauth/GOOGLE/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"authorizationCode\":\"code\",\"redirectUri\":\"http://localhost:5173/cb\"}"));
    }

    private static void preferenceReturns(int status, String body) {
        responseStatus = status;
        responseBody = body;
        delayMillis = 0;
    }

    private static HttpServer startPreference() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(task -> {
                Thread thread = new Thread(task);
                thread.setDaemon(true);
                return thread;
            }));
            server.createContext("/", LoginOnboardingStatusTest::respond);
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void respond(HttpExchange exchange) throws IOException {
        int status = responseStatus;
        byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
        REQUESTS.add(String.join(" ", exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("X-Internal-Key")));
        try (exchange) {
            Thread.sleep(delayMillis);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

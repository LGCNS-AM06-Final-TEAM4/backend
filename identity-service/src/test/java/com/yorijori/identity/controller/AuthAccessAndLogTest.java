package com.yorijori.identity.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yorijori.common.security.TestJwtProperties;
import com.yorijori.identity.domain.AuthSession;
import com.yorijori.identity.repository.AuthSessionRepository;
import com.yorijori.identity.repository.SocialAccountRepository;
import com.yorijori.identity.repository.UserAccountRepository;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 다른 사람의 정보에 접근할 수 없는지, 인증 정보가 로그에 남지 않는지 확인합니다.
 * 구글 호출 코드까지 실제로 지나가도록 GoogleOAuthClient를 가짜로 바꾸지 않고, 가짜 구글 서버를 띄웁니다.
 */
@SpringBootTest(properties = {
        "INTERNAL_API_KEY=" + AuthAccessAndLogTest.INTERNAL_KEY,
        "GOOGLE_CLIENT_SECRET=" + AuthAccessAndLogTest.GOOGLE_CLIENT_SECRET})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class AuthAccessAndLogTest extends TestJwtProperties {

    static final String INTERNAL_KEY = "test-only-internal-key";
    // application-test.yml의 ${random.uuid}는 읽을 때마다 값이 달라져 로그와 비교할 수 없으므로 고정한다
    static final String GOOGLE_CLIENT_SECRET = "test-only-google-client-secret";
    private static final String REFRESH_PATH = "/api/v1/auth/token/refresh";
    private static final String GOOGLE_TOKEN_PREFIX = "google-token-";
    private static final String REJECTED_CODE = "rejected-";

    private static final HttpServer GOOGLE = startGoogle();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private RequestMappingHandlerMapping requestMappingHandlerMapping;
    @Autowired
    private UserAccountRepository users;
    @Autowired
    private SocialAccountRepository socialAccounts;
    @Autowired
    private AuthSessionRepository sessions;
    @Autowired
    private SecretKey jwtSecretKey;

    @DynamicPropertySource
    static void googleUris(DynamicPropertyRegistry registry) {
        String baseUrl = "http://localhost:" + GOOGLE.getAddress().getPort();
        registry.add("identity.auth.google.token-uri", () -> baseUrl + "/token");
        registry.add("identity.auth.google.user-info-uri", () -> baseUrl + "/userinfo");
    }

    @AfterAll
    static void stopGoogle() {
        GOOGLE.stop(0);
    }

    @BeforeEach
    void setUp() {
        sessions.deleteAll();
        socialAccounts.deleteAll();
        users.deleteAll();
    }

    /** 새 API를 추가하면서 실수로 로그인 없이 열어 두면 이 테스트가 실패합니다. */
    @Test
    void onlyLoginAndRefreshAreOpenWithoutUserId() throws Exception {
        Set<String> open = new TreeSet<>();
        for (var entry : requestMappingHandlerMapping.getHandlerMethods().entrySet()) {
            if (!entry.getValue().getBeanType().getPackageName().startsWith("com.yorijori")) {
                continue;
            }
            for (String path : entry.getKey().getPatternValues()) {
                for (var method : entry.getKey().getMethodsCondition().getMethods()) {
                    MockHttpServletResponse response = mockMvc.perform(
                                    request(HttpMethod.valueOf(method.name()), path.replaceAll("\\{[^}]+}", "x")))
                            .andReturn().getResponse();
                    // 재발급처럼 API가 직접 401을 줄 수도 있어, 보안 설정이 막았을 때의 코드(UNAUTHORIZED)까지 확인한다
                    boolean blocked = response.getStatus() == 401
                            && response.getContentAsString().contains("\"code\":\"UNAUTHORIZED\"");
                    if (!blocked) {
                        open.add(method + " " + path);
                    }
                }
            }
        }
        assertThat(open).containsExactly(
                "POST /api/v1/auth/oauth/{provider}/login", "POST " + REFRESH_PATH);

        for (String path : List.of("/actuator/info", "/actuator/env", "/actuator", "/api/v1/auth/logout", "/unknown")) {
            mockMvc.perform(get(path)).andExpect(status().isUnauthorized());
        }
    }

    /** 토큰의 주인은 쿠키로만 정해지고, 요청에 적은 사용자 ID로는 바뀌지 않습니다. */
    @Test
    void userIdHeaderCannotSwitchToAnotherUser() throws Exception {
        LoginResult victim = login("victim", null);
        LoginResult attacker = login("attacker", victim.userId());
        assertThat(attacker.userId()).isNotEqualTo(victim.userId());
        assertThat(subject(attacker.accessToken())).isEqualTo(attacker.userId());

        MockHttpServletResponse response = mockMvc.perform(refreshRequest(attacker.refreshToken())
                        .header("X-User-Id", victim.userId())
                        .header("Authorization", "Bearer " + victim.accessToken()))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(subject(JsonPath.read(response.getContentAsString(), "$.data.accessToken")))
                .isEqualTo(attacker.userId());

        // 다른 사람이 재발급해도 내 로그인은 끊기지 않는다
        mockMvc.perform(refreshRequest(victim.refreshToken())).andExpect(status().isOk());
        // 사용자 ID만 알아서는 재발급할 수 없다
        mockMvc.perform(post(REFRESH_PATH).header("X-User-Id", victim.userId())).andExpect(status().isUnauthorized());
    }

    @Test
    void credentialsAreNotLogged(CapturedOutput output) throws Exception {
        List<String> secrets = new ArrayList<>(List.of(TEST_JWT_SECRET, GOOGLE_CLIENT_SECRET, INTERNAL_KEY));

        // 성공: 로그인, 재발급, 이미 쓴 토큰으로 재발급, 로그아웃
        String code = "code-" + UUID.randomUUID();
        LoginResult login = login(code, null);
        MockHttpServletResponse refreshed = mockMvc.perform(refreshRequest(login.refreshToken()))
                .andExpect(status().isOk()).andReturn().getResponse();
        mockMvc.perform(refreshRequest(login.refreshToken())).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/auth/logout").header("X-User-Id", login.userId())
                        .cookie(new Cookie("refresh_token", refreshed.getCookie("refresh_token").getValue())))
                .andExpect(status().isOk());
        secrets.addAll(List.of(code, GOOGLE_TOKEN_PREFIX + code, login.accessToken(), login.refreshToken(),
                JsonPath.read(refreshed.getContentAsString(), "$.data.accessToken"),
                refreshed.getCookie("refresh_token").getValue()));
        secrets.addAll(sessions.findAll().stream().map(AuthSession::getRefreshTokenHash).toList());

        // 실패: 구글 거절, 콜백 주소 누락, 깨진 JSON, 잘못된 형식, 위조 토큰, 틀린 내부 키
        String rejected = REJECTED_CODE + UUID.randomUUID();
        mockMvc.perform(loginRequest(rejected)).andExpect(status().isUnauthorized());
        String incomplete = "incomplete-" + UUID.randomUUID();
        mockMvc.perform(loginRequest().content("{\"authorizationCode\":\"" + incomplete + "\"}"))
                .andExpect(status().isBadRequest());
        String broken = "broken-" + UUID.randomUUID();
        mockMvc.perform(loginRequest().content("{\"authorizationCode\":\"" + broken))
                .andExpect(status().isBadRequest());
        String wrongType = "wrong-type-" + UUID.randomUUID();
        mockMvc.perform(post("/api/v1/auth/oauth/GOOGLE/login").contentType(MediaType.TEXT_PLAIN).content(wrongType))
                .andExpect(status().isUnsupportedMediaType());
        String forged = "forged-" + UUID.randomUUID();
        mockMvc.perform(refreshRequest(forged)).andExpect(status().isUnauthorized());
        String wrongKey = "wrong-key-" + UUID.randomUUID();
        mockMvc.perform(post("/internal/v1/users/batch").header("X-Internal-Key", wrongKey)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"userIds\":[]}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/internal/v1/users/batch").header("X-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"userIds\":[]}"))
                .andExpect(status().isOk());
        secrets.addAll(List.of(rejected, incomplete, broken, wrongType, forged, wrongKey));

        // 로그 수집이 실제로 되는지 먼저 확인한다
        assertThat(output.getAll()).contains("구글 로그인 실패 (HTTP 400)");
        assertThat(secrets).allSatisfy(secret -> {
            assertThat(secret).isNotBlank();
            // 실패 메시지에 전체 로그를 남기지 않도록 boolean으로 비교한다
            assertThat(output.getAll().contains(secret)).isFalse();
        });
    }

    private LoginResult login(String code, String userIdHeader) throws Exception {
        MockHttpServletRequestBuilder request = loginRequest(code);
        if (userIdHeader != null) {
            request.header("X-User-Id", userIdHeader);
        }
        MockHttpServletResponse response = mockMvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
        String body = response.getContentAsString();
        return new LoginResult(JsonPath.read(body, "$.data.user.userId"), JsonPath.read(body, "$.data.accessToken"),
                response.getCookie("refresh_token").getValue());
    }

    private static MockHttpServletRequestBuilder loginRequest(String code) {
        return loginRequest().content(
                "{\"authorizationCode\":\"" + code + "\",\"redirectUri\":\"http://localhost:5173/cb\"}");
    }

    private static MockHttpServletRequestBuilder loginRequest() {
        return post("/api/v1/auth/oauth/GOOGLE/login").contentType(MediaType.APPLICATION_JSON);
    }

    private static MockHttpServletRequestBuilder refreshRequest(String refreshToken) {
        return post(REFRESH_PATH).cookie(new Cookie("refresh_token", refreshToken));
    }

    private String subject(String accessToken) {
        return NimbusJwtDecoder.withSecretKey(jwtSecretKey).build().decode(accessToken).getSubject();
    }

    /** 인가 코드마다 다른 구글 계정을 돌려주고, rejected-로 시작하는 코드는 구글처럼 400으로 거절합니다. */
    private static HttpServer startGoogle() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/token", exchange -> {
                String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String code = form.replaceAll(".*(?:^|&)code=([^&]+).*", "$1");
                if (code.startsWith(REJECTED_CODE)) {
                    respond(exchange, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"" + code + "\"}");
                } else {
                    respond(exchange, 200, "{\"access_token\":\"" + GOOGLE_TOKEN_PREFIX + code + "\"}");
                }
            });
            server.createContext("/userinfo", exchange -> {
                String token = exchange.getRequestHeaders().getFirst("Authorization").substring("Bearer ".length());
                respond(exchange, 200, "{\"sub\":\"sub-" + token.hashCode() + "\",\"name\":\"홍길동\"}");
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (var out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private record LoginResult(String userId, String accessToken, String refreshToken) {

        // 테스트가 실패해도 토큰이 출력되지 않게 가린다
        @Override
        public String toString() {
            return "LoginResult[userId=" + userId + "]";
        }
    }
}

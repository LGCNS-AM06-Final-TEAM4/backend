package com.yorijori.identity.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.yorijori.common.security.TestJwtProperties;
import com.yorijori.identity.client.GoogleOAuthClient;
import com.yorijori.identity.client.OAuthUserInfo;
import com.yorijori.identity.client.OnboardingStatusClient;
import com.yorijori.identity.client.ProfileImageStorage;
import com.yorijori.identity.domain.OAuthProvider;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** API-ID-007과 EVT-001 발행을 실제 서버·PostgreSQL·Valkey로 확인합니다. 구글, 취향 서비스, 사진 저장소만 가짜입니다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"events.enabled=true", "events.outbox.poll-delay=100ms"})
@ActiveProfiles("pgtest")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class WithdrawalTest extends TestJwtProperties {

    private static final String STREAM = "identity-events";
    private static final String AGREED = "{\"agreed\":true}";

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "identity");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1").withExposedPorts(6379);

    @LocalServerPort
    private int port;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private JsonMapper json;
    @MockitoBean
    private GoogleOAuthClient google;
    @MockitoBean
    private OnboardingStatusClient onboardingStatusClient;
    @MockitoBean
    private ProfileImageStorage imageStorage;

    private String me;
    private String refreshToken;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE user_account, social_account, auth_session, withdrawal_task, withdrawal_ack, outbox_event");
        redis.delete(STREAM);
        given(google.provider()).willReturn(OAuthProvider.GOOGLE);
        Response login = login("sub-1");
        me = login.userId();
        refreshToken = login.refreshToken();
    }

    @Test
    void withdrawsAccountAndRecordsRequest() {
        Response response = withdraw(me, AGREED);

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.body().get("success").asBoolean()).isTrue();
        assertThat(response.body().get("data").propertyNames()).containsExactly("requestId");
        assertThat(response.cookie()).startsWith("refresh_token=;").contains("Path=/api/v1/auth", "Max-Age=0");

        assertThat(status(me)).isEqualTo("WITHDRAWN");
        Map<String, Object> task = jdbc.queryForMap("SELECT * FROM withdrawal_task");
        assertThat(task).containsEntry("request_id", requestId(response)).containsEntry("user_id", me)
                .containsEntry("status", "PENDING").containsEntry("completed_at", null);
        // 탈퇴 시각은 요청 기록과 소셜 계정에 같은 값으로 남는다
        assertThat(jdbc.queryForObject("SELECT count(*) FROM social_account s JOIN withdrawal_task t USING (user_id) "
                + "WHERE s.withdrawn_at = t.requested_at", Integer.class)).isEqualTo(1);
    }

    @Test
    void publishesUserWithdrawnOnce() {
        String requestId = requestId(withdraw(me, AGREED));

        await().atMost(Duration.ofSeconds(10)).until(() -> redis.opsForStream().size(STREAM) == 1);
        MapRecord<String, Object, Object> event = redis.opsForStream().range(STREAM, Range.unbounded()).get(0);
        assertThat(event.getValue()).containsEntry("eventType", "UserWithdrawn").containsEntry("aggregateType", "User")
                .containsEntry("aggregateId", me).containsEntry("aggregateRevision", "1");
        JsonNode payload = json.readTree((String) event.getValue().get("payload"));
        assertThat(payload.propertyNames())
                .containsExactlyInAnyOrder("requestId", "userId", "withdrawnAt", "lifecycleKey");
        assertThat(payload.get("requestId").asString()).isEqualTo(requestId);
        assertThat(payload.get("userId").asString()).isEqualTo(me);
        assertThat(payload.get("lifecycleKey").asString()).isEqualTo(me);
        assertThat(Instant.parse(payload.get("withdrawnAt").asString())).isEqualTo(
                jdbc.queryForObject("SELECT requested_at FROM withdrawal_task", OffsetDateTime.class).toInstant());
    }

    /** 사진을 먼저 지우면 탈퇴가 실패했을 때 되돌릴 수 없으므로, 탈퇴가 저장된 뒤에 지워야 한다. */
    @Test
    void deletesProfileImageAfterWithdrawalIsSaved() {
        setProfileImage("https://img/me.png");
        List<String> statusesAtDelete = new ArrayList<>();
        willAnswer(invocation -> statusesAtDelete.add(status(me))).given(imageStorage).delete("https://img/me.png");

        assertThat(withdraw(me, AGREED).status()).isEqualTo(202);

        assertThat(statusesAtDelete).containsExactly("WITHDRAWN");
    }

    @Test
    void withdrawsWithoutProfileImage() {
        assertThat(withdraw(me, AGREED).status()).isEqualTo(202);

        verify(imageStorage, never()).delete(any());
    }

    @Test
    void endsLoginOnEveryDeviceButNotOfOthers() {
        String otherDevice = login("sub-1").refreshToken();
        Response other = login("sub-2");

        withdraw(me, AGREED);

        assertThat(refresh(refreshToken).status()).isEqualTo(401);
        assertThat(refresh(otherDevice).status()).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_session WHERE user_id = ? AND revoked_at IS NULL",
                Integer.class, me)).isZero();
        assertThat(refresh(other.refreshToken()).status()).isEqualTo(200);
        assertThat(status(other.userId())).isEqualTo("ACTIVE");
    }

    @Test
    void remainingAccessTokenIsRejected() {
        withdraw(me, AGREED);

        assertThat(send(HttpMethod.GET, "/api/v1/users/me", me, null, null).status()).isEqualTo(401);
        Response again = withdraw(me, AGREED);
        assertThat(again.status()).isEqualTo(401);
        assertThat(again.code()).isEqualTo("UNAUTHORIZED");
        assertThat(count("withdrawal_task")).isEqualTo(1);
        assertThat(count("outbox_event")).isEqualTo(1);
    }

    @Test
    void sameGoogleAccountRejoinsAsNewUserEachTime() {
        withdraw(me, AGREED);

        Response rejoined = login("sub-1");
        assertThat(rejoined.status()).isEqualTo(200);
        assertThat(rejoined.body().at("/data/isNewUser").asBoolean()).isTrue();
        assertThat(rejoined.userId()).isNotEqualTo(me);
        // 탈퇴한 회원의 닉네임은 본인도 다시 쓸 수 없다
        assertThat(rejoined.body().at("/data/user/nickname").asString()).matches("홍길동\\d{4}");
        assertThat(status(me)).isEqualTo("WITHDRAWN");

        Response loginAgain = login("sub-1");
        assertThat(loginAgain.userId()).isEqualTo(rejoined.userId());
        assertThat(loginAgain.body().at("/data/isNewUser").asBoolean()).isFalse();

        assertThat(withdraw(rejoined.userId(), AGREED).status()).isEqualTo(202);
        assertThat(login("sub-1").userId()).isNotIn(me, rejoined.userId());
        assertThat(count("user_account")).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"agreed\":false}", "{\"agreed\":null}", "{}"})
    void needsAgreement(String body) {
        expectRejected(withdraw(me, body), 400, "WITHDRAWAL_NOT_AGREED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{\"agreed\":\"동의\"}", "{"})
    void brokenBodyIsRejected(String body) {
        expectRejected(withdraw(me, body), 400, "VALIDATION_ERROR");
    }

    @Test
    void anonymousOrUnknownUserIsUnauthorized() {
        expectRejected(withdraw(null, AGREED), 401, "UNAUTHORIZED");
        expectRejected(withdraw(UUID.randomUUID().toString(), AGREED), 401, "UNAUTHORIZED");
    }

    /** 이벤트를 남기지 못하면 계정도 그대로여서 다시 시도할 수 있어야 한다. */
    @Test
    void failureKeepsAccountAndCanBeRetried() {
        setProfileImage("https://img/me.png");
        jdbc.execute("ALTER TABLE outbox_event ADD CONSTRAINT block_insert CHECK (event_type <> 'UserWithdrawn')");
        try {
            expectRejected(withdraw(me, AGREED), 500, "WITHDRAWAL_FAILED");
        } finally {
            jdbc.execute("ALTER TABLE outbox_event DROP CONSTRAINT block_insert");
        }
        assertThat(withdraw(me, AGREED).status()).isEqualTo(202);
    }

    @RepeatedTest(5)
    void simultaneousRequestsWithdrawOnce() throws Exception {
        assertThat(together(
                () -> withdraw(me, AGREED).status(),
                () -> withdraw(me, AGREED).status())).containsExactlyInAnyOrder(202, 401);
        assertThat(count("withdrawal_task")).isEqualTo(1);
        assertThat(count("outbox_event")).isEqualTo(1);
    }

    /** 앱이 토큰을 재발급하는 순간 탈퇴해도 서로 막히지 않고, 새로 받은 토큰도 쓸 수 없다. */
    @RepeatedTest(10)
    void refreshDuringWithdrawalDoesNotKeepLogin() throws Exception {
        List<Response> refreshed = new ArrayList<>();
        List<Integer> statuses = together(
                () -> withdraw(me, AGREED).status(),
                () -> {
                    Response response = refresh(refreshToken);
                    refreshed.add(response);
                    return response.status();
                });

        assertThat(statuses.get(0)).isEqualTo(202);
        assertThat(statuses.get(1)).isIn(200, 401);
        if (statuses.get(1) == 200) {
            assertThat(refresh(refreshed.get(0).refreshToken()).status()).isEqualTo(401);
        }
    }

    /** 다른 기기에서 로그인하는 도중에 탈퇴하면 탈퇴한 계정으로 로그인되지 않아야 한다. */
    @Test
    void loginDuringWithdrawalFailsAndNextLoginRejoins() {
        given(onboardingStatusClient.isCompleted(me)).willAnswer(invocation -> {
            withdraw(me, AGREED);
            return true;
        });

        Response login = login("sub-1");
        assertThat(login.status()).isEqualTo(401);
        assertThat(login.code()).isEqualTo("OAUTH_FAILED");
        assertThat(login.cookie()).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_session WHERE revoked_at IS NULL", Integer.class))
                .isZero();
        assertThat(login("sub-1").body().at("/data/isNewUser").asBoolean()).isTrue();
    }

    private static List<Integer> together(Callable<Integer> first, Callable<Integer> second) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var a = executor.submit(() -> { barrier.await(); return first.call(); });
            var b = executor.submit(() -> { barrier.await(); return second.call(); });
            return List.of(a.get(), b.get());
        } finally {
            executor.shutdownNow();
        }
    }

    /** 거절하면 계정·로그인·기록·이벤트가 모두 그대로여야 한다. */
    private void expectRejected(Response response, int status, String code) {
        assertThat(response.status()).isEqualTo(status);
        assertThat(response.body().get("success").asBoolean()).isFalse();
        assertThat(response.code()).isEqualTo(code);
        assertThat(response.cookie()).isNull();
        assertThat(status(me)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM social_account WHERE withdrawn_at IS NOT NULL",
                Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_session WHERE revoked_at IS NOT NULL",
                Integer.class)).isZero();
        assertThat(count("withdrawal_task")).isZero();
        assertThat(count("outbox_event")).isZero();
        verify(imageStorage, never()).delete(any());
    }

    private void setProfileImage(String url) {
        jdbc.update("UPDATE user_account SET profile_image_url = ? WHERE user_id = ?", url, me);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private String status(String userId) {
        return jdbc.queryForObject("SELECT status FROM user_account WHERE user_id = ?", String.class, userId);
    }

    private static String requestId(Response response) {
        return response.body().at("/data/requestId").asString();
    }

    private Response login(String subject) {
        given(google.fetchUser(anyString(), anyString()))
                .willReturn(new OAuthUserInfo(OAuthProvider.GOOGLE, subject, "홍길동"));
        return send(HttpMethod.POST, "/api/v1/auth/oauth/GOOGLE/login", null, null,
                "{\"authorizationCode\":\"code\",\"redirectUri\":\"http://localhost:5173/cb\"}");
    }

    private Response refresh(String token) {
        return send(HttpMethod.POST, "/api/v1/auth/token/refresh", null, token, null);
    }

    private Response withdraw(String userId, String body) {
        return send(HttpMethod.DELETE, "/api/v1/users/me", userId, null, body);
    }

    private Response send(HttpMethod method, String path, String userId, String refreshToken, String body) {
        var request = RestClient.builder().requestFactory(new JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + port).build()
                .method(method).uri(path)
                .headers(headers -> {
                    if (userId != null) {
                        headers.set("X-User-Id", userId);
                    }
                    if (refreshToken != null) {
                        headers.set(HttpHeaders.COOKIE, "refresh_token=" + refreshToken);
                    }
                });
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return request.exchange((sent, response) -> new Response(response.getStatusCode().value(),
                json.readTree(response.getBody()), response.getHeaders().getFirst(HttpHeaders.SET_COOKIE)));
    }

    private record Response(int status, JsonNode body, String cookie) {

        String code() {
            return body.at("/error/code").asString();
        }

        String userId() {
            return body.at("/data/user/userId").asString();
        }

        String refreshToken() {
            return cookie.substring("refresh_token=".length(), cookie.indexOf(';'));
        }
    }
}

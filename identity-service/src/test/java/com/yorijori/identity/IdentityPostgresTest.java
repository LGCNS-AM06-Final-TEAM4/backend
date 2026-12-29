package com.yorijori.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.yorijori.common.security.TestJwtProperties;
import com.yorijori.identity.client.GoogleOAuthClient;
import com.yorijori.identity.client.OAuthUserInfo;
import com.yorijori.identity.client.OnboardingStatusClient;
import com.yorijori.identity.domain.AuthSession;
import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.domain.SocialAccount;
import com.yorijori.identity.domain.UserAccount;
import com.yorijori.identity.repository.AuthSessionRepository;
import com.yorijori.identity.repository.SocialAccountRepository;
import com.yorijori.identity.repository.UserAccountRepository;
import com.yorijori.identity.service.TokenProvider;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Flyway 마이그레이션과 동시 재발급을 실제 PostgreSQL 18에서 확인합니다.
 * H2 테스트는 Flyway를 끄고 엔티티로 테이블을 만들기 때문에 마이그레이션을 검증하지 못합니다.
 * Docker가 없으면 이 클래스만 건너뜁니다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("pgtest")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
@ExtendWith(OutputCaptureExtension.class)
class IdentityPostgresTest extends TestJwtProperties {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "identity");

    @MockitoBean
    private GoogleOAuthClient google;
    @MockitoBean
    private OnboardingStatusClient onboardingStatusClient;
    @Autowired
    private Flyway flyway;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserAccountRepository users;
    @Autowired
    private SocialAccountRepository socialAccounts;
    @Autowired
    private AuthSessionRepository sessions;

    @BeforeEach
    void setUp() {
        sessions.deleteAll();
        socialAccounts.deleteAll();
        users.deleteAll();
        given(google.provider()).willReturn(OAuthProvider.GOOGLE);
    }

    @Test
    void migrationsAreAppliedInOrder() {
        List<String> versions = Arrays.stream(flyway.info().applied())
                .map(MigrationInfo::getVersion)
                .filter(Objects::nonNull)
                .map(Object::toString)
                .toList();
        assertThat(versions).containsExactly("1", "2", "3", "4", "5");
    }

    /** V5 전에는 사진 삭제가 실패해도 기록이 없었으므로, 사진이 있던 탈퇴 회원은 한 번 더 지우게 한다. */
    @Test
    void v5SchedulesImageDeleteForExistingWithdrawals() {
        var config = Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .schemas("v5check").defaultSchema("v5check");
        config.target("4").load().migrate();
        jdbc.execute("INSERT INTO v5check.user_account (user_id, nickname, profile_image_url, status) VALUES "
                + "('photo', '사진있음', 'https://img/a.png', 'WITHDRAWN'), ('none', '사진없음', NULL, 'WITHDRAWN')");
        jdbc.execute("INSERT INTO v5check.withdrawal_task (request_id, user_id) VALUES ('r1', 'photo'), ('r2', 'none')");

        config.target("5").load().migrate();

        assertThat(jdbc.queryForList("SELECT request_id, service_name, status, retry_count, "
                + "next_retry_at <= now() AS due FROM v5check.withdrawal_ack")).containsExactly(Map.of(
                "request_id", "r1", "service_name", "identity-service", "status", "PENDING", "retry_count", 0,
                "due", true));
    }

    @Test
    void authSessionUserIdHasIndexWithoutCondition() {
        List<String> definitions = jdbc.queryForList(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'identity' AND tablename = 'auth_session'",
                String.class);
        assertThat(definitions).anySatisfy(definition ->
                assertThat(definition).contains("(user_id)").doesNotContain("WHERE"));
    }

    /** 동시 가입으로 UNIQUE 제약에 걸리면 DB 오류가 로그에 남는다. PostgreSQL은 여기에 겹친 값을 함께 적는다. */
    @Test
    void uniqueViolationDoesNotLogStoredValues(CapturedOutput output) {
        String subject = "google-sub-" + UUID.randomUUID();
        String hash = tokenProvider.hash(tokenProvider.createRefreshToken());
        UserAccount user = users.save(new UserAccount("중복확인"));
        socialAccounts.saveAndFlush(new SocialAccount(user, OAuthProvider.GOOGLE, subject));
        sessions.saveAndFlush(new AuthSession(user, hash, Instant.now().plusSeconds(60)));

        assertThatThrownBy(() -> socialAccounts.saveAndFlush(new SocialAccount(user, OAuthProvider.GOOGLE, subject)))
                .isInstanceOf(DataIntegrityViolationException.class)
                .message().doesNotContain(subject);
        assertThatThrownBy(() -> sessions.saveAndFlush(new AuthSession(user, hash, Instant.now().plusSeconds(60))))
                .isInstanceOf(DataIntegrityViolationException.class)
                .message().doesNotContain(hash);

        assertThat(output.getAll()).contains("duplicate key value").doesNotContain(subject, hash);
    }

    @Test
    void concurrentFirstLoginsCreateOneUser() throws Exception {
        int threads = 4;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        given(google.fetchUser(anyString(), any())).willAnswer(invocation -> {
            barrier.await();
            return new OAuthUserInfo(OAuthProvider.GOOGLE, "sub-1", "홍길동");
        });
        Callable<Integer> task = () -> mockMvc.perform(post("/api/v1/auth/oauth/GOOGLE/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"authorizationCode\":\"code\",\"redirectUri\":\"http://localhost:5173/cb\"}"))
                .andReturn().getResponse().getStatus();
        var executor = Executors.newFixedThreadPool(threads);
        try {
            for (var future : executor.invokeAll(IntStream.range(0, threads).mapToObj(i -> task).toList())) {
                assertThat(future.get()).isEqualTo(200);
            }
        } finally {
            executor.shutdownNow();
        }
        assertThat(users.count()).isEqualTo(1);
        assertThat(sessions.count()).isEqualTo(threads);
    }

    @Test
    void onlyOneOfConcurrentRefreshesSucceeds() throws Exception {
        String refreshToken = tokenProvider.createRefreshToken();
        UserAccount user = users.save(new UserAccount("동시요청"));
        sessions.save(new AuthSession(user, tokenProvider.hash(refreshToken), Instant.now().plusSeconds(60)));

        int threads = 8;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        Callable<Integer> task = () -> {
            barrier.await();
            return mockMvc.perform(post("/api/v1/auth/token/refresh").cookie(new Cookie("refresh_token", refreshToken)))
                    .andReturn().getResponse().getStatus();
        };
        List<Integer> statuses = new ArrayList<>();
        var executor = Executors.newFixedThreadPool(threads);
        try {
            for (var future : executor.invokeAll(IntStream.range(0, threads).mapToObj(i -> task).toList())) {
                statuses.add(future.get());
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(statuses).filteredOn(status -> status == 200).hasSize(1);
        assertThat(statuses).filteredOn(status -> status == 401).hasSize(threads - 1);
        assertThat(sessions.findAll()).filteredOn(session -> session.getRevokedAt() == null).hasSize(1);
    }
}

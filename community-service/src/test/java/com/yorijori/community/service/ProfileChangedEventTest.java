package com.yorijori.community.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.yorijori.community.FakeIdentityServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** EVT-004를 Valkey 스트림에 직접 넣어 확인한다. identity-service의 발행은 WBS 3.1.4에서 구현한다. */
@SpringBootTest(properties = {
        "events.enabled=true",
        "events.retry-delay=100ms",
        "events.unknown-hold=1s",
        "clients.internal-key=test-key",
        "spring.cloud.openfeign.client.config.default.read-timeout=300",
        "resilience4j.circuitbreaker.configs.default.wait-duration-in-open-state=300ms"})
@ActiveProfiles("pgtest")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class ProfileChangedEventTest {

    private static final String STREAM = "identity-events";
    private static final String GROUP = "community-service";
    private static final String DEAD_STREAM = STREAM + ":" + GROUP + ":dead";

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "community");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1").withExposedPorts(6379);

    private static final FakeIdentityServer identity = new FakeIdentityServer();

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private CircuitBreakerRegistry circuitBreakers;

    @Autowired
    @Qualifier("eventWorkers")
    private SmartLifecycle subscriber;

    @DynamicPropertySource
    static void identityUrl(DynamicPropertyRegistry registry) {
        registry.add("clients.identity.url", identity::url);
    }

    @AfterAll
    static void stopIdentity() {
        identity.stop();
    }

    @BeforeEach
    void setUp() {
        subscriber.stop();
        identity.requests.clear();
        identity.returnsUser("u1", "새이름", "https://img/me.png");
        circuitBreakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        redis.delete(List.of(STREAM, DEAD_STREAM));
        jdbc.execute("TRUNCATE post, post_product, post_photo, post_hashtag, post_like, post_bookmark, inbox_event");
        insertPost("mine-1", "u1");
        insertPost("mine-2", "u1");
        insertPost("other", "u2");
        subscriber.start();
    }

    @AfterEach
    void stop() {
        subscriber.stop();
    }

    @Test
    void changesNicknameOfAllPostsByAuthor() {
        identity.returnsUser("u1", "새이름", "https://img/me.png");
        publish("e1", "u1", 1);
        awaitAcknowledged();

        assertThat(nickname("mine-1")).isEqualTo("새이름");
        assertThat(nickname("mine-2")).isEqualTo("새이름");
        assertThat(nickname("other")).isEqualTo("처음");
        assertThat(identity.requests).containsExactly("POST /internal/v1/users/batch test-key {\"userIds\":[\"u1\"]}");
    }

    @Test
    void ignoresDuplicateAndOutdatedEventsPerUser() {
        identity.returnsUser("u1", "둘째", "https://img/me.png");
        publish("e2", "u1", 2);
        awaitAcknowledged();

        identity.returnsUser("u1", "셋째", "https://img/me.png");
        publish("e1", "u1", 1);
        publish("e2-again", "u1", 2);
        publish("e2", "u1", 3);
        awaitAcknowledged();
        assertThat(nickname("mine-1")).isEqualTo("둘째");
        assertThat(identity.requests).hasSize(1);

        publish("e3", "u1", 3);
        awaitAcknowledged();
        assertThat(nickname("mine-1")).isEqualTo("셋째");

        // 다른 사용자의 revision과는 비교하지 않는다
        identity.returnsUser("u2", "남", "https://img/u2.png");
        publish("other-1", "u2", 1);
        awaitAcknowledged();
        assertThat(nickname("other")).isEqualTo("남");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 200, 401, 429, 500}) // 0은 연결 끊김, 200은 응답 지연
    void keepsRetryingUntilIdentityRecovers(int status) {
        identity.status = status;
        identity.delayMillis = status == 200 ? 1000 : 0;
        publish("e1", "u1", 1);

        // 그 밖의 오류를 포기하는 횟수(5번)를 넘겨도 버리지 않는다
        await().atMost(Duration.ofSeconds(15)).until(() -> identity.requests.size() > 7);
        assertThat(redis.hasKey(DEAD_STREAM)).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox_event", Integer.class)).isZero();
        assertThat(nickname("mine-1")).isEqualTo("처음");

        identity.returnsUser("u1", "새이름", "https://img/me.png");
        awaitAcknowledged();
        assertThat(nickname("mine-1")).isEqualTo("새이름");
    }

    @Test
    void invalidEventIsSetAsideAndNextEventIsProcessed() {
        publishRaw("no-user", "ProfileChanged", "u1", 1, "{\"changedAt\":\"2026-12-22T05:00:00Z\"}");
        publishRaw("null-payload", "ProfileChanged", "u1", 1, "null");
        awaitAcknowledged();
        assertThat(redis.opsForStream().size(DEAD_STREAM)).isEqualTo(2);
        assertThat(identity.requests).isEmpty();

        identity.status = 400; // identity가 받지 않는 형식의 ID
        publish("bad-id", "u1", 1);
        awaitAcknowledged();
        assertThat(redis.opsForStream().size(DEAD_STREAM)).isEqualTo(3);

        identity.returnsUser("someone-else", "남", "https://img/x.png");
        publish("unknown-user", "u1", 1);
        awaitAcknowledged();
        assertThat(redis.opsForStream().size(DEAD_STREAM)).isEqualTo(4);

        identity.returnsUser("u1", "정상", "https://img/me.png");
        publish("ok", "u1", 1);
        awaitAcknowledged();
        assertThat(nickname("mine-1")).isEqualTo("정상");
    }

    /** 회원 탈퇴(EVT-001) 처리는 WBS 3.6.12에서 만든다. 그때까지 버리지 않고 격리 스트림에 남긴다. */
    @Test
    void userWithdrawnIsKeptInDeadStreamWithoutBlockingOthers() {
        publishRaw("withdrawn", "UserWithdrawn", "u1", 9, "{\"userId\":\"u1\"}");
        publish("e1", "u1", 1);
        awaitAcknowledged();

        assertThat(nickname("mine-1")).isEqualTo("새이름");
        assertThat(redis.<String, String>opsForStream().range(DEAD_STREAM, Range.unbounded())).singleElement()
                .satisfies(dead -> assertThat(dead.getValue()).containsEntry("eventId", "withdrawn")
                        .containsEntry("eventType", "UserWithdrawn").containsEntry("payload", "{\"userId\":\"u1\"}"));
    }

    private void insertPost(String feedId, String authorUserId) {
        jdbc.update("""
                INSERT INTO post (post_id, author_user_id, author_nickname_snapshot, purchase_combination_id,
                                  purchase_order_id, purchase_verified_at, title, situation_code)
                VALUES (?, ?, '처음', ?, 'o1', now(), '제목', 'PARTY')""", feedId, authorUserId, "pc-" + feedId);
    }

    private String nickname(String feedId) {
        return jdbc.queryForObject("SELECT author_nickname_snapshot FROM post WHERE post_id = ?", String.class, feedId);
    }

    private void publish(String eventId, String userId, int revision) {
        publishRaw(eventId, "ProfileChanged", userId, revision, """
                {"userId":"%s","changedAt":"2026-12-22T05:00:00Z"}""".formatted(userId));
    }

    private void publishRaw(String eventId, String eventType, String userId, int revision, String payload) {
        redis.opsForStream().add(MapRecord.create(STREAM, Map.of(
                "eventId", eventId, "eventType", eventType, "aggregateType", "User", "aggregateId", userId,
                "aggregateRevision", String.valueOf(revision), "schemaVersion", "1",
                "occurredAt", "2026-12-22T05:00:00Z", "payload", payload)));
    }

    private void awaitAcknowledged() {
        String lastId = redis.<String, String>opsForStream()
                .reverseRange(STREAM, Range.unbounded()).get(0).getId().getValue();
        await().atMost(Duration.ofSeconds(15)).ignoreExceptions().until(() ->
                redis.opsForStream().groups(STREAM).stream().anyMatch(group ->
                        group.lastDeliveredId().equals(lastId) && group.pendingCount() == 0));
    }
}

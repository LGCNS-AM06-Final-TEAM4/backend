package com.yorijori.community.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** EVT-004를 Valkey 스트림에 직접 넣어 확인한다. identity-service의 발행은 WBS 3.1.4에서 구현한다. */
@SpringBootTest(properties = {"events.enabled=true", "events.retry-delay=100ms"})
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

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    @Qualifier("identityEventSubscriber")
    private EventStreamSubscriber subscriber;

    @BeforeEach
    void setUp() {
        subscriber.stop();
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
        publish("e1", "u1", 1, "새이름");
        awaitAcknowledged();

        assertThat(nickname("mine-1")).isEqualTo("새이름");
        assertThat(nickname("mine-2")).isEqualTo("새이름");
        assertThat(nickname("other")).isEqualTo("처음");
    }

    @Test
    void ignoresDuplicateAndOutdatedEventsPerUser() {
        publish("e2", "u1", 2, "둘째");
        publish("e1", "u1", 1, "첫째");
        publish("e2-again", "u1", 2, "같은판");
        publish("e2", "u1", 3, "중복");
        // 다른 사용자의 revision과는 비교하지 않는다
        publish("other-1", "u2", 1, "남");
        awaitAcknowledged();

        assertThat(nickname("mine-1")).isEqualTo("둘째");
        assertThat(nickname("other")).isEqualTo("남");

        publish("e3", "u1", 3, "셋째");
        awaitAcknowledged();
        assertThat(nickname("mine-1")).isEqualTo("셋째");
    }

    @Test
    void invalidEventIsSetAsideAndNextEventIsProcessed() {
        publishRaw("no-nickname", "ProfileChanged", "u1", 1, "{\"userId\":\"u1\"}");
        publishRaw("null-payload", "ProfileChanged", "u1", 1, "null");
        publish("too-long", "u1", 1, "열한글자가넘는아주긴닉네임");
        publishRaw("other-type", "SomethingElse", "u1", 9, "x");
        publish("ok", "u1", 1, "정상");
        awaitAcknowledged();

        assertThat(redis.opsForStream().size(DEAD_STREAM)).isEqualTo(3);
        assertThat(nickname("mine-1")).isEqualTo("정상");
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

    private void publish(String eventId, String userId, int revision, String nickname) {
        publishRaw(eventId, "ProfileChanged", userId, revision, """
                {"userId":"%s","nickname":"%s","profileImageUrl":null,"changedAt":"2026-12-22T05:00:00Z"}"""
                .formatted(userId, nickname));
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

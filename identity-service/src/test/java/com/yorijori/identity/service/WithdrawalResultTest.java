package com.yorijori.identity.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.yorijori.common.event.EventEnvelope;
import com.yorijori.common.security.TestJwtProperties;
import com.yorijori.identity.client.ProfileImageStorage;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.awaitility.core.ThrowingRunnable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * EVT-007 수신과 재시도를 실제 PostgreSQL·Valkey로 확인합니다. 사진 저장소만 가짜입니다.
 * 재시도 간격은 1시간으로 두고, 시간이 된 상황은 next_retry_at을 당겨서 만듭니다.
 */
@SpringBootTest(properties = {
        "events.enabled=true",
        "events.outbox.poll-delay=100ms",
        "identity.withdrawal.retry-delays=1h,1h",
        "identity.withdrawal.check-delay=100ms"})
@ActiveProfiles("pgtest")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class WithdrawalResultTest extends TestJwtProperties {

    private static final String RESULTS = "withdrawal-results";
    private static final String DEAD = "withdrawal-results:identity-service:dead";
    private static final String IMAGE = "https://img/me.png";
    private static final List<String> SERVICES = List.of("preference-service", "catalog-service",
            "combination-service", "order-service", "community-service");

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "identity");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1").withExposedPorts(6379);

    @Autowired
    private WithdrawalService withdrawalService;
    @Autowired
    private WithdrawalResultService resultService;
    @Autowired
    private WithdrawalRetryService retryService;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private StringRedisTemplate redis;
    @MockitoBean
    private ProfileImageStorage imageStorage;

    private String userId;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE user_account, social_account, auth_session, withdrawal_task, withdrawal_ack, "
                + "outbox_event, inbox_event");
    }

    @Test
    void completesWhenEveryServiceIsDone() {
        String requestId = withdraw(null);

        SERVICES.subList(0, 4).forEach(service -> send(requestId, service, "DONE", null));
        eventually(() -> assertThat(count("withdrawal_ack")).isEqualTo(4));
        assertThat(task(requestId)).containsEntry("status", "PENDING").containsEntry("completed_at", null);

        send(requestId, SERVICES.get(4), "DONE", null);
        eventually(() -> assertThat(task(requestId)).containsEntry("status", "COMPLETED"));
        assertThat(task(requestId).get("completed_at")).isNotNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM withdrawal_ack WHERE status = 'DONE' "
                + "AND processed_at = '2026-12-28T01:02:03Z' AND next_retry_at IS NULL", Integer.class)).isEqualTo(5);
        assertThat(jdbc.queryForList("SELECT DISTINCT source_service FROM inbox_event", String.class))
                .containsExactlyInAnyOrderElementsOf(SERVICES);
    }

    @Test
    void failureIsRecordedAndScheduledWithoutUnblockingAccount() {
        String requestId = withdraw(null);

        send(requestId, "order-service", "FAILED", "DATA_INTEGRITY_ERROR");

        eventually(() -> assertThat(ack(requestId, "order-service")).containsEntry("status", "FAILED")
                .containsEntry("error_code", "DATA_INTEGRITY_ERROR").containsEntry("retry_count", 0));
        assertThat(jdbc.queryForObject("SELECT next_retry_at BETWEEN now() + interval '59 minutes' "
                + "AND now() + interval '61 minutes' FROM withdrawal_ack", Boolean.class)).isTrue();
        assertThat(task(requestId)).containsEntry("status", "PENDING");
        assertThat(jdbc.queryForObject("SELECT status FROM user_account", String.class)).isEqualTo("WITHDRAWN");
        assertThat(published()).hasSize(1);
    }

    @Test
    void retryPublishesSameEventAgain() {
        String requestId = withdraw(null);
        send(requestId, "order-service", "FAILED", "X");
        eventually(() -> ack(requestId, "order-service"));

        makeDue(requestId, "order-service");

        eventually(() -> assertThat(published()).hasSize(2));
        assertThat(published().stream().map(event -> event.get("eventId")).distinct()).hasSize(1);
        assertThat(ack(requestId, "order-service")).containsEntry("retry_count", 1);
        assertThat(ack(requestId, "order-service").get("next_retry_at")).isNotNull();

        send(requestId, "order-service", "DONE", null);
        eventually(() -> assertThat(ack(requestId, "order-service")).containsEntry("status", "DONE")
                .containsEntry("error_code", null).containsEntry("next_retry_at", null));
    }

    @Test
    void stopsWhenLastRetryFailsAndResumesOnLateSuccess() {
        String requestId = withdraw(null);
        send(requestId, "order-service", "FAILED", "X");
        eventually(() -> ack(requestId, "order-service"));
        for (int retry = 1; retry <= 2; retry++) {
            int expected = retry;
            makeDue(requestId, "order-service");
            eventually(() -> assertThat(ack(requestId, "order-service")).containsEntry("retry_count", expected));
        }
        assertThat(task(requestId)).containsEntry("status", "PENDING");

        send(requestId, "order-service", "FAILED", "X");
        eventually(() -> assertThat(task(requestId)).containsEntry("status", "FAILED"));
        assertThat(ack(requestId, "order-service")).containsEntry("next_retry_at", null);
        eventually(() -> assertThat(published()).hasSize(3));

        send(requestId, "order-service", "DONE", null);
        eventually(() -> assertThat(task(requestId)).containsEntry("status", "PENDING"));
        SERVICES.forEach(service -> send(requestId, service, "DONE", null));
        eventually(() -> assertThat(task(requestId)).containsEntry("status", "COMPLETED"));
    }

    @Test
    void stopsWhenLastRetryHasNoAnswer() {
        String requestId = withdraw(null);
        send(requestId, "order-service", "FAILED", "X");
        eventually(() -> ack(requestId, "order-service"));
        jdbc.update("UPDATE withdrawal_ack SET retry_count = 2");

        makeDue(requestId, "order-service");

        eventually(() -> assertThat(task(requestId)).containsEntry("status", "FAILED"));
        assertThat(ack(requestId, "order-service")).containsEntry("next_retry_at", null)
                .containsEntry("retry_count", 2);
        assertThat(published()).hasSize(1);
    }

    /** 운영자가 다시 시도하게 하는 방법: 횟수를 0으로 돌리고 시각을 지금으로 둔다. */
    @Test
    void canBeRestartedByResettingRetry() {
        String requestId = withdraw(null);
        send(requestId, "order-service", "FAILED", "X");
        eventually(() -> ack(requestId, "order-service"));
        jdbc.update("UPDATE withdrawal_ack SET retry_count = 2");
        makeDue(requestId, "order-service");
        eventually(() -> assertThat(task(requestId)).containsEntry("status", "FAILED"));

        jdbc.update("UPDATE withdrawal_ack SET retry_count = 0, next_retry_at = now()");

        eventually(() -> assertThat(published()).hasSize(2));
        assertThat(task(requestId)).containsEntry("status", "PENDING");
    }

    @Test
    void lateFailureDoesNotUndoDone() {
        String requestId = withdraw(null);
        send(requestId, "order-service", "DONE", null);
        String late = send(requestId, "order-service", "FAILED", "X");

        eventually(() -> assertThat(processed(late)).isEqualTo(1));
        assertThat(ack(requestId, "order-service")).containsEntry("status", "DONE")
                .containsEntry("error_code", null).containsEntry("next_retry_at", null);
    }

    @Test
    void sameEventIsAppliedOnce() {
        String requestId = withdraw(null);
        String eventId = send(requestId, "order-service", "FAILED", "X");
        eventually(() -> ack(requestId, "order-service"));
        jdbc.update("UPDATE withdrawal_ack SET error_code = 'KEPT'");

        send(eventId, payload(requestId, "order-service", "FAILED", "X"));
        String next = send(requestId, "catalog-service", "DONE", null);

        eventually(() -> assertThat(processed(next)).isEqualTo(1));
        assertThat(processed(eventId)).isEqualTo(1);
        assertThat(ack(requestId, "order-service")).containsEntry("error_code", "KEPT");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "null", value = {
            "unknown | order-service    | DONE   | null | 2026-12-28T01:02:03Z",
            "null    | order-service    | DONE   | null | 2026-12-28T01:02:03Z",
            "mine    | payment-service  | DONE   | null | 2026-12-28T01:02:03Z",
            "mine    | identity-service | DONE   | null | 2026-12-28T01:02:03Z",
            "mine    | null             | DONE   | null | 2026-12-28T01:02:03Z",
            "mine    | order-service    | OK     | null | 2026-12-28T01:02:03Z",
            "mine    | order-service    | PENDING| null | 2026-12-28T01:02:03Z",
            "mine    | order-service    | null   | null | 2026-12-28T01:02:03Z",
            "mine    | order-service    | DONE   | null | 어제",
            "mine    | order-service    | DONE   | null | null",
            "mine    | order-service    | FAILED | 회원 hong 처리 실패 | 2026-12-28T01:02:03Z"})
    void brokenResultIsQuarantinedAndNextIsProcessed(String request, String service, String status, String errorCode,
                                                     String processedAt) {
        String requestId = withdraw(null);
        String target = "mine".equals(request) ? requestId : request;

        String broken = send(UUID.randomUUID().toString(), payload(target, service, status, errorCode, processedAt));
        send(requestId, "catalog-service", "DONE", null);

        eventually(() -> assertThat(ack(requestId, "catalog-service")).containsEntry("status", "DONE"));
        assertThat(count("withdrawal_ack")).isEqualTo(1);
        assertThat(events(DEAD).stream().map(event -> event.get("eventId"))).contains(broken);
    }

    @Test
    void deletedProfileImageIsRecordedAsDone() {
        List<Map<String, Object>> beforeDelete = new ArrayList<>();
        willAnswer(invocation -> {
            beforeDelete.addAll(jdbc.queryForList("SELECT status, next_retry_at FROM withdrawal_ack"));
            return true;
        }).given(imageStorage).delete(IMAGE);

        String requestId = withdraw(IMAGE);

        // 지우기 전에 서버가 꺼져도 다시 지울 수 있게 먼저 남겨 둔다
        assertThat(beforeDelete).hasSize(1);
        assertThat(beforeDelete.get(0)).containsEntry("status", "PENDING");
        assertThat(beforeDelete.get(0).get("next_retry_at")).isNotNull();
        assertThat(ack(requestId, "identity-service")).containsEntry("status", "DONE")
                .containsEntry("next_retry_at", null);
    }

    @Test
    void failedImageDeleteIsRetriedAndHoldsCompletion() {
        willAnswer(invocation -> false).given(imageStorage).delete(IMAGE);
        String requestId = withdraw(IMAGE);
        assertThat(ack(requestId, "identity-service")).containsEntry("status", "FAILED")
                .containsEntry("error_code", "PROFILE_IMAGE_DELETE_FAILED").containsEntry("retry_count", 0);

        SERVICES.forEach(service -> send(requestId, service, "DONE", null));
        eventually(() -> assertThat(count("withdrawal_ack")).isEqualTo(6));
        assertThat(task(requestId)).containsEntry("status", "PENDING");

        willAnswer(invocation -> true).given(imageStorage).delete(IMAGE);
        makeDue(requestId, "identity-service");

        eventually(() -> assertThat(task(requestId)).containsEntry("status", "COMPLETED"));
        verify(imageStorage, times(2)).delete(IMAGE);
        assertThat(published()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void imageDeleteStopsAfterLastRetry(boolean throwing) {
        willAnswer(invocation -> {
            if (throwing) {
                throw new IllegalStateException("예상하지 못한 오류");
            }
            return false;
        }).given(imageStorage).delete(IMAGE);
        String requestId = withdraw(IMAGE);
        for (int retry = 1; retry <= 2; retry++) {
            int expected = retry;
            makeDue(requestId, "identity-service");
            eventually(() -> assertThat(ack(requestId, "identity-service")).containsEntry("retry_count", expected));
        }

        eventually(() -> assertThat(task(requestId)).containsEntry("status", "FAILED"));
        verify(imageStorage, times(3)).delete(IMAGE);
    }

    /** 배포 중에는 태스크 둘이 함께 떠 있어 같은 시각에 재시도와 수신을 할 수 있다. */
    @RepeatedTest(5)
    void simultaneousRetriesRunOnce() throws Exception {
        String requestId = withdraw(null);
        send(requestId, "order-service", "FAILED", "X");
        eventually(() -> ack(requestId, "order-service"));
        makeDue(requestId, "order-service");

        together(Collections.nCopies(4, retryService::retryDue));

        assertThat(ack(requestId, "order-service")).containsEntry("retry_count", 1);
    }

    @RepeatedTest(5)
    void simultaneousResultsStillComplete() throws Exception {
        String requestId = withdraw(null);

        together(SERVICES.stream().<Runnable>map(service -> () -> resultService.apply(new EventEnvelope(
                UUID.randomUUID().toString(), "WithdrawalProcessed", "withdrawal_request", service, 2, "1",
                OffsetDateTime.now(), payload(requestId, service, "DONE", null)))).toList());

        assertThat(task(requestId)).containsEntry("status", "COMPLETED");
    }

    private static void together(List<Runnable> jobs) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(jobs.size());
        var executor = Executors.newFixedThreadPool(jobs.size());
        try {
            for (var future : executor.invokeAll(jobs.stream().map(job -> Executors.callable(() -> {
                try {
                    barrier.await();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                job.run();
            })).toList())) {
                future.get();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private String withdraw(String imageUrl) {
        userId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO user_account (user_id, nickname, profile_image_url) VALUES (?, '탈퇴회원', ?)",
                userId, imageUrl);
        String requestId = withdrawalService.withdraw(userId, true);
        eventually(() -> assertThat(published()).hasSize(1));
        return requestId;
    }

    private String send(String requestId, String service, String status, String errorCode) {
        return send(UUID.randomUUID().toString(), payload(requestId, service, status, errorCode));
    }

    private String send(String eventId, String payload) {
        redis.opsForStream().add(RESULTS, Map.of("eventId", eventId, "eventType", "WithdrawalProcessed",
                "aggregateType", "withdrawal_request", "aggregateId", "request", "aggregateRevision", "1",
                "schemaVersion", "evt-007.v1", "occurredAt", "2026-12-28T01:02:03Z", "payload", payload));
        return eventId;
    }

    private static String payload(String requestId, String service, String status, String errorCode) {
        return payload(requestId, service, status, errorCode, "2026-12-28T01:02:03Z");
    }

    private static String payload(String requestId, String service, String status, String errorCode,
                                  String processedAt) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("requestId", requestId);
        fields.put("serviceName", service);
        fields.put("status", status);
        fields.put("errorCode", errorCode);
        fields.put("processedAt", processedAt);
        return JsonMapper.shared().writeValueAsString(fields);
    }

    private void makeDue(String requestId, String service) {
        jdbc.update("UPDATE withdrawal_ack SET next_retry_at = now() WHERE request_id = ? AND service_name = ?",
                requestId, service);
    }

    private Map<String, Object> task(String requestId) {
        return jdbc.queryForMap("SELECT * FROM withdrawal_task WHERE request_id = ?", requestId);
    }

    private Map<String, Object> ack(String requestId, String service) {
        return jdbc.queryForMap("SELECT * FROM withdrawal_ack WHERE request_id = ? AND service_name = ?",
                requestId, service);
    }

    private int processed(String eventId) {
        return jdbc.queryForObject("SELECT count(*) FROM inbox_event WHERE event_id = ?", Integer.class, eventId);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    /** 이 회원의 탈퇴 이벤트. 다시 보낸 것도 따로 센다. */
    private List<Map<Object, Object>> published() {
        return events("identity-events").stream().filter(event -> userId.equals(event.get("aggregateId"))).toList();
    }

    private List<Map<Object, Object>> events(String stream) {
        List<MapRecord<String, Object, Object>> records = redis.opsForStream().range(stream, Range.unbounded());
        return records.stream().map(MapRecord::getValue).toList();
    }

    private static void eventually(ThrowingRunnable assertion) {
        await().atMost(Duration.ofSeconds(10)).ignoreExceptions().untilAsserted(assertion);
    }
}

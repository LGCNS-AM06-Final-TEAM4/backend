package com.yorijori.order.repository;

import com.yorijori.order.domain.Ids;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * orders__outbox_event 쓰기·읽기.
 * - CartItemsAdded: 담기가 성공한 트랜잭션에서 남긴다 (내부 기록용, 외부 스트림 발행 대상 아님)
 * - OrderPaid (EVT-002): 결제(ORD-011·012)가 PAID가 된 트랜잭션에서 남긴다
 * - WithdrawalProcessed (EVT-007): 탈퇴(EVT-001) 처리 결과 (예정)
 * 발행 대상 event_type은 OutboxPublisher가 published_at IS NULL 행을 읽어 Redis Streams로 발행한다.
 */
@Repository
public class OutboxRepository {

    public static final String CART_ITEMS_ADDED = "CartItemsAdded";
    public static final String ORDER_PAID = "OrderPaid";
    public static final String WITHDRAWAL_PROCESSED = "WithdrawalProcessed";

    public record OutboxRow(String eventId, String eventType, String aggregateType, String aggregateId,
                            long aggregateRevision, String schemaVersion, String payload,
                            OffsetDateTime occurredAt, int attemptCount) {}

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public OutboxRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** aggregateRevision = 담은 뒤의 cart.version */
    public void cartItemsAdded(String cartId, long cartVersion, String userId, String entryId, String entryKind,
                               int addedProductCount) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.ofHours(9));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userId", userId);
        payload.put("entryId", entryId);
        payload.put("entryKind", entryKind);
        payload.put("addedProductCount", addedProductCount);
        payload.put("occurredAt", now.toString());
        insert(Ids.eventId(), CART_ITEMS_ADDED, "cart", cartId, cartVersion, "cart-items-added.v1", payload, now);
    }

    /**
     * EVT-002 모의 결제 완료 (팀 API 명세서 '서비스 간 연동').
     * aggregate_revision 2 (PENDING 1 → PAID 2).
     * payload: orderId, userId, orderedAt, purchaseCombinationIds []
     */
    public void orderPaid(String orderId, String userId, OffsetDateTime orderedAt,
                          List<String> purchaseCombinationIds) {
        String eventId = Ids.eventId();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderId", orderId);
        payload.put("userId", userId);
        // toString()은 초가 0이면 "11:23+09:00"처럼 초를 빼므로 형식을 고정한다 (API 응답 orderedAt과 같게)
        payload.put("orderedAt", orderedAt.truncatedTo(ChronoUnit.SECONDS)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        payload.put("purchaseCombinationIds", purchaseCombinationIds);
        insert(eventId, ORDER_PAID, "purchase_order", orderId, 2, "evt-002.v1", payload, orderedAt);
    }

    /**
     * EVT-007 탈퇴 데이터 삭제 결과 (팀 API 명세서 '서비스 간 연동').
     * payload: requestId, serviceName, status (DONE | FAILED), errorCode, processedAt
     */
    public void withdrawalProcessed(String requestId, long revision, String status, String errorCode,
                                    OffsetDateTime processedAt) {
        String eventId = Ids.eventId();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", requestId);
        payload.put("serviceName", "order-service");
        payload.put("status", status);
        payload.put("errorCode", errorCode);
        payload.put("processedAt", processedAt.truncatedTo(ChronoUnit.SECONDS)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        insert(eventId, WITHDRAWAL_PROCESSED, "withdrawal_request", requestId, revision,
                "evt-007.v1", payload, processedAt);
    }

    /** 아직 발행되지 않은 외부 발행 대상 이벤트 ID 목록 (오래된 것부터). */
    public List<String> findPendingIds(Collection<String> eventTypes, int maxAttempts, int limit) {
        if (eventTypes.isEmpty() || limit <= 0) {
            return List.of();
        }
        return jdbc.sql("""
                        SELECT event_id
                          FROM orders__outbox_event
                         WHERE published_at IS NULL
                           AND event_type IN (:types)
                           AND attempt_count < :maxAttempts
                         ORDER BY occurred_at ASC, event_id ASC
                         LIMIT :limit
                        """)
                .param("types", eventTypes)
                .param("maxAttempts", maxAttempts)
                .param("limit", limit)
                .query(String.class)
                .list();
    }

    /**
     * 단건 발행용 잠금 (FOR UPDATE SKIP LOCKED).
     * 여러 인스턴스가 동시에 돌아도 같은 행을 중복 선점하지 않는다. 트랜잭션 안에서 부른다.
     */
    public Optional<OutboxRow> lockPending(String eventId) {
        return jdbc.sql("""
                        SELECT event_id, event_type, aggregate_type, aggregate_id, aggregate_revision,
                               schema_version, payload::text AS payload, occurred_at, attempt_count
                          FROM orders__outbox_event
                         WHERE event_id = :id AND published_at IS NULL
                         FOR UPDATE SKIP LOCKED
                        """)
                .param("id", eventId)
                .query((rs, i) -> new OutboxRow(
                        rs.getString("event_id"),
                        rs.getString("event_type"),
                        rs.getString("aggregate_type"),
                        rs.getString("aggregate_id"),
                        rs.getLong("aggregate_revision"),
                        rs.getString("schema_version"),
                        rs.getString("payload"),
                        rs.getObject("occurred_at", OffsetDateTime.class),
                        rs.getInt("attempt_count")))
                .optional();
    }

    public void markPublished(String eventId) {
        jdbc.sql("""
                        UPDATE orders__outbox_event
                           SET published_at = CURRENT_TIMESTAMP,
                               attempt_count = attempt_count + 1
                         WHERE event_id = :id
                        """)
                .param("id", eventId)
                .update();
    }

    public void recordAttempt(String eventId) {
        jdbc.sql("""
                        UPDATE orders__outbox_event
                           SET attempt_count = attempt_count + 1
                         WHERE event_id = :id
                        """)
                .param("id", eventId)
                .update();
    }

    private void insert(String eventId, String type, String aggregateType, String aggregateId, long revision, String schemaVersion,
                        Map<String, Object> payload, OffsetDateTime occurredAt) {
        jdbc.sql("""
                        INSERT INTO orders__outbox_event
                               (event_id, event_type, aggregate_type, aggregate_id, aggregate_revision, schema_version,
                                payload, occurred_at)
                        VALUES (:id, :type, :aggType, :aggId, :revision, :schema, CAST(:payload AS jsonb), :occurredAt)
                        """)
                .param("id", eventId)
                .param("type", type)
                .param("aggType", aggregateType)
                .param("aggId", aggregateId)
                .param("revision", revision)
                .param("schema", schemaVersion)
                .param("payload", json.writeValueAsString(payload))
                .param("occurredAt", occurredAt)
                .update();
    }
}

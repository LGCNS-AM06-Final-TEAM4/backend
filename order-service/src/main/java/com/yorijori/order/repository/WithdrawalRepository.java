package com.yorijori.order.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Optional;

/**
 * EVT-001 회원 탈퇴 차단 영속화(orders__withdrawal_state) 및 order-service 사용자 데이터 일괄 삭제.
 * - 수신 확인(BLOCKED 영속화)과 삭제 완료(DONE)를 구분한다
 * - DONE은 이전 FAILED로 되돌리지 않는다
 * - 삭제는 외래키·종속 관계를 지켜 자식 테이블부터 지운다
 */
@Repository
public class WithdrawalRepository {

    public static final String STATUS_BLOCKED = "BLOCKED";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_FAILED = "FAILED";

    public record StateRow(String requestId, String userId, String lifecycleKey, String status, String errorCode) {}

    public record DeleteCounts(int cartItems, int cartEntries, int carts,
                               int savedItems, int savedCombinations,
                               int purchasedCombinations, int orderLines, int orderGroups,
                               int exclusions, int stockResults, int orders, int receipts) {
        public int total() {
            return cartItems + cartEntries + carts + savedItems + savedCombinations
                    + purchasedCombinations + orderLines + orderGroups
                    + exclusions + stockResults + orders + receipts;
        }
    }

    private final JdbcClient jdbc;

    public WithdrawalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 같은 사용자의 탈퇴·장바구니·저장 조합 작업이 겹치지 않도록 트랜잭션 단위 잠금. */
    public void lockUser(String userId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('withdrawal:' || :userId, 0))")
                .param("userId", userId)
                .query((rs, i) -> 1)
                .single();
    }

    public Optional<StateRow> findByRequestId(String requestId) {
        return jdbc.sql("""
                        SELECT request_id, user_id, lifecycle_key, status, error_code
                          FROM orders__withdrawal_state
                         WHERE request_id = :requestId
                         FOR UPDATE
                        """)
                .param("requestId", requestId)
                .query((rs, i) -> new StateRow(
                        rs.getString("request_id"),
                        rs.getString("user_id"),
                        rs.getString("lifecycle_key"),
                        rs.getString("status"),
                        rs.getString("error_code")))
                .optional();
    }

    /** 해당 사용자의 특정 수명(lifecycleKey)이 차단 영속화되어 있는지 확인. */
    public boolean isLifecycleBlocked(String userId, String lifecycleKey) {
        Integer count = jdbc.sql("""
                        SELECT count(*)
                          FROM orders__withdrawal_state
                         WHERE user_id = :userId AND lifecycle_key = :lifecycleKey
                        """)
                .param("userId", userId)
                .param("lifecycleKey", lifecycleKey)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    /** 탈퇴 요청 수신 즉시 차단을 영속화한다 (BLOCKED). */
    public void insertBlocked(String requestId, String userId, String lifecycleKey, OffsetDateTime withdrawnAt) {
        jdbc.sql("""
                        INSERT INTO orders__withdrawal_state
                               (request_id, user_id, lifecycle_key, status, withdrawn_at)
                        VALUES (:requestId, :userId, :lifecycleKey, :status, :withdrawnAt)
                        """)
                .param("requestId", requestId)
                .param("userId", userId)
                .param("lifecycleKey", lifecycleKey)
                .param("status", STATUS_BLOCKED)
                .param("withdrawnAt", withdrawnAt)
                .update();
    }

    public void touch(String requestId) {
        jdbc.sql("UPDATE orders__withdrawal_state SET updated_at = CURRENT_TIMESTAMP WHERE request_id = :requestId")
                .param("requestId", requestId)
                .update();
    }

    /** DONE으로 확정한다. 이미 DONE이면 0을 돌려준다. */
    public boolean markDone(String requestId, OffsetDateTime completedAt) {
        return jdbc.sql("""
                        UPDATE orders__withdrawal_state
                           SET status = :done,
                               error_code = NULL,
                               completed_at = :completedAt,
                               updated_at = CURRENT_TIMESTAMP
                         WHERE request_id = :requestId
                           AND status <> :done
                        """)
                .param("done", STATUS_DONE)
                .param("completedAt", completedAt)
                .param("requestId", requestId)
                .update() == 1;
    }

    /**
     * FAILED로 기록하되 차단은 유지한다. 이미 DONE인 요청은 절대 FAILED로 되돌리지 않는다.
     * 실제로 FAILED가 반영됐으면 true, 이미 DONE이라 무시됐으면 false.
     */
    public boolean markFailed(String requestId, String errorCode) {
        return jdbc.sql("""
                        UPDATE orders__withdrawal_state
                           SET status = :failed,
                               error_code = :errorCode,
                               updated_at = CURRENT_TIMESTAMP
                         WHERE request_id = :requestId
                           AND status <> :done
                        """)
                .param("failed", STATUS_FAILED)
                .param("errorCode", errorCode)
                .param("requestId", requestId)
                .param("done", STATUS_DONE)
                .update() == 1;
    }

    /**
     * order-service가 소유한 해당 사용자의 데이터를 자식 → 부모 순서로 모두 삭제한다.
     * (장바구니, 저장/임시 조합, 구매 조합, 주문/그룹/줄/제외/재고결과, 멱등 영수증)
     */
    public DeleteCounts deleteAllUserData(String userId) {
        int cartItems = jdbc.sql("""
                        DELETE FROM orders__cart_item
                         WHERE entry_id IN (
                             SELECT e.entry_id
                               FROM orders__cart_entry e
                               JOIN orders__cart c ON c.cart_id = e.cart_id
                              WHERE c.user_id = :userId
                         )
                        """).param("userId", userId).update();

        int cartEntries = jdbc.sql("""
                        DELETE FROM orders__cart_entry
                         WHERE cart_id IN (SELECT cart_id FROM orders__cart WHERE user_id = :userId)
                        """).param("userId", userId).update();

        int carts = jdbc.sql("DELETE FROM orders__cart WHERE user_id = :userId")
                .param("userId", userId).update();

        int savedItems = jdbc.sql("""
                        DELETE FROM orders__saved_combination_item
                         WHERE saved_combination_id IN (
                             SELECT saved_combination_id FROM orders__saved_combination WHERE user_id = :userId
                         )
                        """).param("userId", userId).update();

        int savedCombinations = jdbc.sql("DELETE FROM orders__saved_combination WHERE user_id = :userId")
                .param("userId", userId).update();

        int purchasedCombinations = jdbc.sql("""
                        DELETE FROM orders__purchased_combination
                         WHERE user_id = :userId
                            OR order_group_id IN (
                                SELECT g.order_group_id
                                  FROM orders__order_group g
                                  JOIN orders__purchase_order o ON o.order_id = g.order_id
                                 WHERE o.user_id = :userId
                            )
                        """).param("userId", userId).update();

        int orderLines = jdbc.sql("""
                        DELETE FROM orders__order_line
                         WHERE order_group_id IN (
                             SELECT g.order_group_id
                               FROM orders__order_group g
                               JOIN orders__purchase_order o ON o.order_id = g.order_id
                              WHERE o.user_id = :userId
                         )
                        """).param("userId", userId).update();

        int orderGroups = jdbc.sql("""
                        DELETE FROM orders__order_group
                         WHERE order_id IN (SELECT order_id FROM orders__purchase_order WHERE user_id = :userId)
                        """).param("userId", userId).update();

        int exclusions = jdbc.sql("""
                        DELETE FROM orders__checkout_exclusion
                         WHERE order_id IN (SELECT order_id FROM orders__purchase_order WHERE user_id = :userId)
                        """).param("userId", userId).update();

        int stockResults = jdbc.sql("""
                        DELETE FROM orders__checkout_stock_result
                         WHERE order_id IN (SELECT order_id FROM orders__purchase_order WHERE user_id = :userId)
                        """).param("userId", userId).update();

        int orders = jdbc.sql("DELETE FROM orders__purchase_order WHERE user_id = :userId")
                .param("userId", userId).update();

        int receipts = jdbc.sql("DELETE FROM orders__command_receipt WHERE user_id = :userId")
                .param("userId", userId).update();

        return new DeleteCounts(cartItems, cartEntries, carts, savedItems, savedCombinations,
                purchasedCombinations, orderLines, orderGroups, exclusions, stockResults, orders, receipts);
    }

    /** 로컬 삭제 검증: 탈퇴 대상 사용자의 주요 소유 테이블에 남은 행 수를 합산한다 (0이어야 DONE). */
    public int countRemainingUserData(String userId) {
        Integer remaining = jdbc.sql("""
                        SELECT (SELECT count(*) FROM orders__cart WHERE user_id = :userId)
                             + (SELECT count(*) FROM orders__saved_combination WHERE user_id = :userId)
                             + (SELECT count(*) FROM orders__purchased_combination WHERE user_id = :userId)
                             + (SELECT count(*) FROM orders__purchase_order WHERE user_id = :userId)
                             + (SELECT count(*) FROM orders__command_receipt WHERE user_id = :userId)
                        """)
                .param("userId", userId)
                .query(Integer.class)
                .single();
        return remaining == null ? 0 : remaining;
    }
}

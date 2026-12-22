package com.yorijori.order.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Optional;

/**
 * EVT-001 회원 탈퇴 상태 관리(withdrawal_state).
 * - 팀 결정: 회원 탈퇴는 데이터를 바로 지우지 않고 상태로 관리한다. order-service의 사용자 데이터는 그대로 보관하고,
 *   이 사용자의 API 요청·이벤트를 막는다 (보관 기간 이후 파기는 팀 결정 후)
 * - 수신 확인(BLOCKED 영속화)과 상태 전환 완료(DONE)를 구분한다
 * - DONE은 이전 FAILED로 되돌리지 않는다
 */
@Repository
public class WithdrawalRepository {

    public static final String STATUS_BLOCKED = "BLOCKED";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_FAILED = "FAILED";

    public record StateRow(String requestId, String userId, String lifecycleKey, String status, String errorCode) {}

    private final JdbcClient jdbc;

    public WithdrawalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 같은 사용자의 탈퇴·장바구니·결제·저장 조합 작업이 겹치지 않도록 트랜잭션 단위 잠금.
     * 장바구니·결제(cart 행 FOR UPDATE)와 저장 조합·EVT-005(saved_combination 잠금)가 쓰는 잠금도 함께 잡아,
     * 진행 중인 작업이 끝난 뒤에 탈퇴 상태가 기록되고 그 뒤 작업은 막히게 한다.
     */
    public void lockUser(String userId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('withdrawal:' || :userId, 0))")
                .param("userId", userId)
                .query((rs, i) -> 1)
                .single();
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('saved_combination:' || :userId, 0))")
                .param("userId", userId)
                .query((rs, i) -> 1)
                .single();
        jdbc.sql("SELECT 1 FROM cart WHERE user_id = :userId FOR UPDATE")
                .param("userId", userId)
                .query((rs, i) -> 1)
                .list();
    }

    public Optional<StateRow> findByRequestId(String requestId) {
        return jdbc.sql("""
                        SELECT request_id, user_id, lifecycle_key, status, error_code
                          FROM withdrawal_state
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

    /** 탈퇴 요청을 받은(BLOCKED·FAILED·DONE) 사용자인지. 이 사용자의 API 요청과 이벤트는 처리하지 않는다. */
    public boolean isWithdrawn(String userId) {
        return Boolean.TRUE.equals(jdbc.sql("SELECT EXISTS (SELECT 1 FROM withdrawal_state WHERE user_id = :userId)")
                .param("userId", userId)
                .query(Boolean.class)
                .single());
    }

    /** 탈퇴 요청 수신 즉시 차단을 영속화한다 (BLOCKED). */
    public void insertBlocked(String requestId, String userId, String lifecycleKey, OffsetDateTime withdrawnAt) {
        jdbc.sql("""
                        INSERT INTO withdrawal_state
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
        jdbc.sql("UPDATE withdrawal_state SET updated_at = CURRENT_TIMESTAMP WHERE request_id = :requestId")
                .param("requestId", requestId)
                .update();
    }

    /** DONE으로 확정한다. 이미 DONE이면 0을 돌려준다. */
    public boolean markDone(String requestId, OffsetDateTime completedAt) {
        return jdbc.sql("""
                        UPDATE withdrawal_state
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
                        UPDATE withdrawal_state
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
}

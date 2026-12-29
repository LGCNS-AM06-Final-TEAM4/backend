package com.yorijori.preference.repository;

import com.yorijori.preference.dto.UserWithdrawnEvent;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 탈퇴 처리 상태. 사용자 행을 잠근 트랜잭션 안에서만 호출한다. */
@Repository
@RequiredArgsConstructor
public class WithdrawalRepository {
    public record Operation(UserWithdrawnEvent request, boolean done) {}

    private final JdbcTemplate db;

    /** 요청 ID나 사용자가 겹치는 기록. 정상이면 같은 요청 하나이거나 없다. */
    public List<Operation> related(UserWithdrawnEvent request) {
        return db.query("""
                SELECT withdrawal_request_id,user_id,source_lifecycle_key,state='LOCAL_DONE'
                  FROM preference.privacy_operation WHERE withdrawal_request_id=? OR user_id=?
                """, (rs, n) -> new Operation(new UserWithdrawnEvent(rs.getString(1), rs.getString(2), rs.getString(3)),
                rs.getBoolean(4)), request.requestId(), request.userId());
    }

    public void block(UserWithdrawnEvent request) {
        db.update("""
                INSERT INTO preference.privacy_operation(withdrawal_request_id,user_id,source_lifecycle_key,state)
                VALUES (?,?,?,'BLOCKED')
                """, request.requestId(), request.userId(), request.lifecycleKey());
    }

    /** @return blocked_at과 같은 DB 시계로 남긴 완료 시각. 이미 끝난 요청이면 비어 있다 */
    public Optional<OffsetDateTime> complete(String requestId) {
        return db.query("""
                UPDATE preference.privacy_operation SET state='LOCAL_DONE',completed_at=CURRENT_TIMESTAMP
                 WHERE withdrawal_request_id=? AND state='BLOCKED' RETURNING completed_at
                """, (rs, n) -> rs.getObject(1, OffsetDateTime.class), requestId).stream().findFirst();
    }

    public boolean blocked(String requestId) {
        return db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM preference.privacy_operation
                                WHERE withdrawal_request_id=? AND state='BLOCKED')
                """, Boolean.class, requestId);
    }
}

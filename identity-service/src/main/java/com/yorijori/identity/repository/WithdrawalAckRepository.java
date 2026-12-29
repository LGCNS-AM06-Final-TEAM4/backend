package com.yorijori.identity.repository;

import com.yorijori.identity.domain.WithdrawalAck;
import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface WithdrawalAckRepository extends JpaRepository<WithdrawalAck, WithdrawalAck.Id> {

    @Query("SELECT a FROM WithdrawalAck a WHERE a.id.requestId = :requestId")
    List<WithdrawalAck> findByRequestId(String requestId);

    /** 다시 시도할 시각이 된 탈퇴 요청. 오래 기다린 것부터입니다. */
    @Query("""
            SELECT a.id.requestId FROM WithdrawalAck a
             WHERE a.nextRetryAt <= :now
             GROUP BY a.id.requestId
             ORDER BY MIN(a.nextRetryAt)
            """)
    List<String> findRequestIdsToRetry(Instant now, Limit limit);
}

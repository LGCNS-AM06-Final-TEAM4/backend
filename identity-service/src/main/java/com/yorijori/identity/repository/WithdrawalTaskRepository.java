package com.yorijori.identity.repository;

import com.yorijori.identity.domain.WithdrawalTask;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface WithdrawalTaskRepository extends JpaRepository<WithdrawalTask, String> {

    /** 여러 서비스의 결과와 재시도를 차례로 반영하도록 행을 잠급니다. 트랜잭션 안에서 부릅니다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<WithdrawalTask> findByRequestId(String requestId);
}

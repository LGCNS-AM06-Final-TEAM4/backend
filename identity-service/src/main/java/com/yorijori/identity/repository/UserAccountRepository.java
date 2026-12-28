package com.yorijori.identity.repository;

import com.yorijori.identity.domain.UserAccount;
import com.yorijori.identity.domain.UserStatus;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface UserAccountRepository extends JpaRepository<UserAccount, String> {

    boolean existsByNickname(String nickname);

    boolean existsByNicknameAndUserIdNot(String nickname, String userId);

    boolean existsByUserIdAndStatus(String userId, UserStatus status);

    /** 같은 회원의 수정을 차례로 처리하도록 행을 잠급니다. 트랜잭션 안에서 부릅니다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<UserAccount> findByUserIdAndStatus(String userId, UserStatus status);
}

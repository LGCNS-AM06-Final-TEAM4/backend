package com.yorijori.identity.repository;

import com.yorijori.identity.domain.UserAccount;
import com.yorijori.identity.domain.UserStatus;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserAccountRepository extends JpaRepository<UserAccount, String> {

    boolean existsByNickname(String nickname);

    boolean existsByUserIdAndStatus(String userId, UserStatus status);
}

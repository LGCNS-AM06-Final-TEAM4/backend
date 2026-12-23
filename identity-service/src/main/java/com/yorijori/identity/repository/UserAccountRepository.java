package com.yorijori.identity.repository;

import com.yorijori.identity.domain.UserAccount;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserAccountRepository extends JpaRepository<UserAccount, String> {

    boolean existsByNickname(String nickname);
}

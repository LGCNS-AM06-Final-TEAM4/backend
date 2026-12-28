package com.yorijori.identity.repository;

import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.domain.SocialAccount;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SocialAccountRepository extends JpaRepository<SocialAccount, String> {

    @EntityGraph(attributePaths = "user")
    Optional<SocialAccount> findByProviderAndProviderSubjectAndWithdrawnAtIsNull(
            OAuthProvider provider, String providerSubject);

    /** 회원과 가입할 때 쓴 소셜 계정을 한 번에 조회합니다. */
    @EntityGraph(attributePaths = "user")
    Optional<SocialAccount> findFirstByUserUserIdOrderByCreatedAt(String userId);

    @Modifying
    @Query("update SocialAccount s set s.withdrawnAt = :now where s.user.userId = :userId and s.withdrawnAt is null")
    void markWithdrawn(@Param("userId") String userId, @Param("now") Instant now);
}

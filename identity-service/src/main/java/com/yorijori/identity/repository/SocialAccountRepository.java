package com.yorijori.identity.repository;

import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.domain.SocialAccount;
import java.util.Optional;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SocialAccountRepository extends JpaRepository<SocialAccount, String> {

    @EntityGraph(attributePaths = "user")
    Optional<SocialAccount> findByProviderAndProviderSubject(OAuthProvider provider, String providerSubject);

    /** 회원과 가입할 때 쓴 소셜 계정을 한 번에 조회합니다. */
    @EntityGraph(attributePaths = "user")
    Optional<SocialAccount> findFirstByUserUserIdOrderByCreatedAt(String userId);
}

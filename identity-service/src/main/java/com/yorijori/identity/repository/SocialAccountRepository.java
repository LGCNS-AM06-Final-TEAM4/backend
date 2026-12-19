package com.yorijori.identity.repository;

import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.domain.SocialAccount;
import java.util.Optional;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SocialAccountRepository extends JpaRepository<SocialAccount, String> {

    @EntityGraph(attributePaths = "user")
    Optional<SocialAccount> findByProviderAndProviderSubject(OAuthProvider provider, String providerSubject);
}

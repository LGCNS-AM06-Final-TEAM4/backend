package com.yorijori.identity.repository;

import com.yorijori.identity.domain.AuthSession;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AuthSessionRepository extends JpaRepository<AuthSession, String> {

    @EntityGraph(attributePaths = "user")
    Optional<AuthSession> findByRefreshTokenHash(String refreshTokenHash);

    /** 유효한 세션만 끊습니다. 같은 토큰으로 동시에 호출하면 하나만 1을 받고 나머지는 0을 받습니다. */
    @Modifying(clearAutomatically = true)
    @Query("""
            update AuthSession s set s.revokedAt = :now
            where s.refreshTokenHash = :hash and s.revokedAt is null and s.expiresAt > :now
            """)
    int revokeIfActive(@Param("hash") String refreshTokenHash, @Param("now") Instant now);

    /** 모든 기기의 세션을 끊습니다. */
    @Modifying
    @Query("update AuthSession s set s.revokedAt = :now where s.user.userId = :userId and s.revokedAt is null")
    void revokeAll(@Param("userId") String userId, @Param("now") Instant now);
}

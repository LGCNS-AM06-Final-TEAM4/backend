package com.yorijori.identity.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.identity.client.OAuthClient;
import com.yorijori.identity.client.OAuthUserInfo;
import com.yorijori.identity.client.OnboardingStatusClient;
import com.yorijori.identity.config.AuthProperties;
import com.yorijori.identity.domain.AuthSession;
import com.yorijori.identity.domain.SocialAccount;
import com.yorijori.identity.domain.UserAccount;
import com.yorijori.identity.domain.UserStatus;
import com.yorijori.identity.dto.SocialLoginRequest;
import com.yorijori.identity.dto.SocialLoginResponse;
import com.yorijori.identity.dto.TokenRefreshResponse;
import com.yorijori.identity.exception.AuthErrorCode;
import com.yorijori.identity.repository.AuthSessionRepository;
import com.yorijori.identity.repository.SocialAccountRepository;
import com.yorijori.identity.repository.UserAccountRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class AuthService {

    private final List<OAuthClient> oauthClients;
    private final OnboardingStatusClient onboardingStatusClient;
    private final NicknameGenerator nicknameGenerator;
    private final TokenProvider tokenProvider;
    private final UserAccountRepository userAccountRepository;
    private final SocialAccountRepository socialAccountRepository;
    private final AuthSessionRepository authSessionRepository;
    private final TransactionTemplate transactionTemplate;
    private final AuthProperties properties;

    public SocialLoginResult login(String provider, SocialLoginRequest request) {
        // 외부 호출은 DB 트랜잭션 밖에서 합니다.
        OAuthUserInfo userInfo = findClient(provider)
                .fetchUser(request.authorizationCode(), request.redirectUri());

        String refreshToken = tokenProvider.createRefreshToken();
        String refreshTokenHash = tokenProvider.hash(refreshToken);
        LoginUser loginUser = findOrRegisterWithRetry(userInfo, refreshTokenHash);
        UserAccount user = loginUser.user();

        // 방금 가입한 회원은 온보딩 기록이 있을 수 없어 조회하지 않습니다.
        boolean onboardingCompleted = false;
        if (!loginUser.isNewUser()) {
            // 조회에 실패하면 로그인도 실패하므로 세션을 저장하기 전에 확인합니다.
            onboardingCompleted = onboardingStatusClient.isCompleted(user.getUserId());
            transactionTemplate.executeWithoutResult(status -> saveSessionIfActive(user.getUserId(), refreshTokenHash));
        }

        SocialLoginResponse response = new SocialLoginResponse(
                tokenProvider.createAccessToken(user.getUserId()),
                properties.jwt().accessTtl().toSeconds(),
                loginUser.isNewUser(),
                onboardingCompleted,
                SocialLoginResponse.User.from(user));
        return new SocialLoginResult(response, refreshToken);
    }

    /** 재발급할 때마다 refresh token을 새로 바꾸고 이전 토큰은 바로 무효화합니다. */
    public TokenRefreshResult refresh(String refreshToken) {
        if (refreshToken == null) {
            throw new BusinessException(AuthErrorCode.INVALID_REFRESH_TOKEN);
        }
        String newRefreshToken = tokenProvider.createRefreshToken();
        String userId = transactionTemplate.execute(status ->
                rotateSession(tokenProvider.hash(refreshToken), tokenProvider.hash(newRefreshToken)));

        TokenRefreshResponse response = new TokenRefreshResponse(
                tokenProvider.createAccessToken(userId), properties.jwt().accessTtl().toSeconds());
        return new TokenRefreshResult(response, newRefreshToken);
    }

    /** 토큰이 없거나 이미 끊긴 세션이어도 로그아웃된 상태이므로 성공으로 봅니다. */
    public void logout(String refreshToken) {
        if (refreshToken == null) {
            return;
        }
        transactionTemplate.executeWithoutResult(status ->
                authSessionRepository.revokeIfActive(tokenProvider.hash(refreshToken), Instant.now()));
    }

    private String rotateSession(String oldHash, String newHash) {
        Instant now = Instant.now();
        if (authSessionRepository.revokeIfActive(oldHash, now) == 0) {
            throw new BusinessException(AuthErrorCode.INVALID_REFRESH_TOKEN);
        }
        UserAccount user = authSessionRepository.findByRefreshTokenHash(oldHash).orElseThrow().getUser();
        if (user.getStatus() == UserStatus.WITHDRAWN) {
            // 재발급하는 사이에 탈퇴하면 세션이 남아 있을 수 있습니다.
            throw new BusinessException(AuthErrorCode.INVALID_REFRESH_TOKEN);
        }
        authSessionRepository.save(new AuthSession(user, newHash, now.plus(properties.jwt().refreshTtl())));
        return user.getUserId();
    }

    private OAuthClient findClient(String provider) {
        // TODO 카카오는 2.2.4에서 KakaoOAuthClient를 추가하면 지원됩니다. 그전까지는 UNSUPPORTED_PROVIDER입니다.
        return oauthClients.stream()
                .filter(client -> client.provider().name().equals(provider))
                .findFirst()
                .orElseThrow(() -> new BusinessException(AuthErrorCode.UNSUPPORTED_PROVIDER));
    }

    /**
     * 동시에 가입하면 소셜 계정이나 닉네임의 UNIQUE 제약에 걸릴 수 있습니다.
     * 새 트랜잭션에서 처음부터 다시 하면 먼저 만들어진 회원을 찾거나 새 닉네임을 만듭니다.
     */
    private LoginUser findOrRegisterWithRetry(OAuthUserInfo userInfo, String refreshTokenHash) {
        int maxAttempts = properties.nickname().maxAttempts();
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionTemplate.execute(status -> findOrRegister(userInfo, refreshTokenHash));
            } catch (DataIntegrityViolationException e) {
                if (attempt >= maxAttempts) {
                    throw e;
                }
            }
        }
    }

    /**
     * 새 회원은 세션까지 한 트랜잭션에 저장합니다. 세션 저장에 실패하면 가입도 취소됩니다.
     * 탈퇴한 계정은 복구하지 않고 새 회원으로 가입시킵니다.
     */
    private LoginUser findOrRegister(OAuthUserInfo userInfo, String refreshTokenHash) {
        Optional<SocialAccount> existing = socialAccountRepository
                .findByProviderAndProviderSubjectAndWithdrawnAtIsNull(userInfo.provider(), userInfo.providerSubject());
        UserAccount user = existing.map(SocialAccount::getUser).orElseGet(() -> register(userInfo));

        if (existing.isEmpty()) {
            saveSession(user, refreshTokenHash);
        }
        return new LoginUser(user, existing.isEmpty());
    }

    /** 온보딩 여부를 조회하는 사이에 탈퇴했으면 로그인도 실패합니다. 다시 로그인하면 새 회원으로 가입됩니다. */
    private void saveSessionIfActive(String userId, String refreshTokenHash) {
        UserAccount user = userAccountRepository.findByUserIdAndStatus(userId, UserStatus.ACTIVE)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.OAUTH_FAILED));
        saveSession(user, refreshTokenHash);
    }

    private void saveSession(UserAccount user, String refreshTokenHash) {
        authSessionRepository.saveAndFlush(
                new AuthSession(user, refreshTokenHash, Instant.now().plus(properties.jwt().refreshTtl())));
    }

    private UserAccount register(OAuthUserInfo userInfo) {
        String nickname = nicknameGenerator.generate(userInfo.name(), userAccountRepository::existsByNickname);
        UserAccount user = userAccountRepository.saveAndFlush(new UserAccount(nickname));
        socialAccountRepository.saveAndFlush(
                new SocialAccount(user, userInfo.provider(), userInfo.providerSubject()));
        return user;
    }

    private record LoginUser(UserAccount user, boolean isNewUser) {
    }
}

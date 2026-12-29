package com.yorijori.identity.service;

import com.yorijori.common.event.EventOutbox;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.identity.config.WithdrawalProperties;
import com.yorijori.identity.domain.UserAccount;
import com.yorijori.identity.domain.UserStatus;
import com.yorijori.identity.domain.WithdrawalAck;
import com.yorijori.identity.domain.WithdrawalTask;
import com.yorijori.identity.exception.UserErrorCode;
import com.yorijori.identity.repository.AuthSessionRepository;
import com.yorijori.identity.repository.SocialAccountRepository;
import com.yorijori.identity.repository.UserAccountRepository;
import com.yorijori.identity.repository.WithdrawalAckRepository;
import com.yorijori.identity.repository.WithdrawalTaskRepository;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** API-ID-007 회원 탈퇴. 계정 차단, 탈퇴 요청 기록, EVT-001(회원 탈퇴)을 한 트랜잭션으로 저장합니다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class WithdrawalService {

    static final String USER_WITHDRAWN = "UserWithdrawn";

    private final UserAccountRepository users;
    private final SocialAccountRepository socialAccounts;
    private final AuthSessionRepository sessions;
    private final WithdrawalTaskRepository tasks;
    private final WithdrawalAckRepository acks;
    private final WithdrawalImageRemover imageRemover;
    private final WithdrawalProperties properties;
    private final EventOutbox outbox;
    private final TransactionTemplate transaction;

    /** @return 탈퇴 요청 ID */
    public String withdraw(String userId, boolean agreed) {
        if (!agreed) {
            throw new BusinessException(UserErrorCode.WITHDRAWAL_NOT_AGREED);
        }
        Saved saved;
        try {
            saved = transaction.execute(status -> save(userId));
        } catch (BusinessException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("회원 탈퇴 처리 실패: userId={}", userId, e);
            throw new BusinessException(UserErrorCode.WITHDRAWAL_FAILED);
        }
        if (saved.profileImageUrl() != null) {
            // 탈퇴가 되돌려지면 사진도 그대로 있어야 하므로 커밋한 뒤에 지웁니다.
            imageRemover.remove(saved.requestId(), saved.profileImageUrl());
        }
        return saved.requestId();
    }

    private Saved save(String userId) {
        UserAccount user = users.findByUserIdAndStatus(userId, UserStatus.ACTIVE)
                .orElseThrow(() -> new BusinessException(CommonErrorCode.UNAUTHORIZED));
        // DB는 마이크로초까지 저장하므로 이벤트에도 같은 값이 나가도록 맞춥니다.
        Instant withdrawnAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        user.withdraw();
        WithdrawalTask task = tasks.save(new WithdrawalTask(user, withdrawnAt));
        users.flush();
        socialAccounts.markWithdrawn(userId, withdrawnAt);
        sessions.revokeAll(userId, withdrawnAt);
        // 재가입하면 새 userId를 만들므로 userId가 곧 계정 수명 식별자(lifecycleKey)입니다.
        outbox.append(USER_WITHDRAWN, "User", userId, user.getVersion(), "1", withdrawnAt.atOffset(ZoneOffset.UTC),
                new UserWithdrawn(task.getRequestId(), userId, withdrawnAt.toString(), userId));
        if (user.getProfileImageUrl() != null) {
            // 사진을 지우기 전에 서버가 꺼져도 다시 지울 수 있게 함께 저장합니다.
            WithdrawalAck image = new WithdrawalAck(task.getRequestId(), WithdrawalResultService.SELF);
            image.scheduleFirstRetry(withdrawnAt, properties.retryDelays());
            acks.save(image);
        }
        return new Saved(task.getRequestId(), user.getProfileImageUrl());
    }

    /** @param profileImageUrl 탈퇴한 회원이 쓰던 사진. 없으면 null */
    private record Saved(String requestId, String profileImageUrl) {
    }

    private record UserWithdrawn(String requestId, String userId, String withdrawnAt, String lifecycleKey) {
    }
}

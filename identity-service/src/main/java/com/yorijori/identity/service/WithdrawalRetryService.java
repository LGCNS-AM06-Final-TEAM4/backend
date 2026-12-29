package com.yorijori.identity.service;

import com.yorijori.common.event.EventOutbox;
import com.yorijori.identity.config.WithdrawalProperties;
import com.yorijori.identity.domain.WithdrawalAck;
import com.yorijori.identity.domain.WithdrawalTask;
import com.yorijori.identity.repository.WithdrawalAckRepository;
import com.yorijori.identity.repository.WithdrawalTaskRepository;
import java.time.Instant;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 끝나지 않은 탈퇴 처리를 다시 시도합니다. 다른 서비스에는 EVT-001을 같은 eventId로 다시 보내고(이미 끝낸 서비스는
 * inbox로 거릅니다), 프로필 사진은 직접 다시 지웁니다. 아직 결과를 보낸 적 없는 서비스는 대상이 아닙니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "events.enabled", havingValue = "true", matchIfMissing = true)
public class WithdrawalRetryService {

    private static final Limit BATCH_SIZE = Limit.of(100);

    private final WithdrawalTaskRepository tasks;
    private final WithdrawalAckRepository acks;
    private final WithdrawalResultService results;
    private final WithdrawalImageRemover imageRemover;
    private final EventOutbox outbox;
    private final WithdrawalProperties properties;
    private final TransactionTemplate transaction;

    @Scheduled(fixedDelayString = "${identity.withdrawal.check-delay}",
            initialDelayString = "${identity.withdrawal.check-delay}")
    public void retryDue() {
        for (String requestId : acks.findRequestIdsToRetry(Instant.now(), BATCH_SIZE)) {
            try {
                // 사진을 지우는 동안 DB 연결과 잠금을 잡고 있지 않도록 커밋한 뒤에 지웁니다.
                Optional<String> imageUrl = transaction.execute(status -> start(requestId));
                imageUrl.ifPresent(url -> imageRemover.remove(requestId, url));
            } catch (RuntimeException e) {
                log.error("탈퇴 처리 재시도 실패: requestId={}", requestId, e);
            }
        }
    }

    /** @return 다시 지울 프로필 사진 */
    private Optional<String> start(String requestId) {
        WithdrawalTask task = tasks.findByRequestId(requestId).orElseThrow();
        Instant now = Instant.now();
        boolean republish = false;
        boolean removeImage = false;
        for (WithdrawalAck ack : acks.findByRequestId(requestId)) {
            // 잠금을 기다리는 동안 결과가 왔거나 다른 태스크가 먼저 시도했을 수 있습니다.
            if (!ack.isRetryDue(now)) {
                continue;
            }
            if (!ack.startRetry(now, properties.retryDelays())) {
                WithdrawalResultService.logGivenUp(ack);
            } else if (ack.getServiceName().equals(WithdrawalResultService.SELF)) {
                removeImage = true;
            } else {
                republish = true;
            }
        }
        if (republish) {
            outbox.requeueLatest(WithdrawalService.USER_WITHDRAWN, task.getUser().getUserId());
        }
        results.refresh(task);
        return removeImage ? Optional.of(task.getUser().getProfileImageUrl()) : Optional.empty();
    }
}

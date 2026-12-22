package com.yorijori.order.service;

import com.yorijori.order.domain.InvalidEventException;
import com.yorijori.order.dto.UserWithdrawnEvent;
import com.yorijori.order.repository.InboxRepository;
import com.yorijori.order.repository.OutboxRepository;
import com.yorijori.order.repository.WithdrawalRepository;
import com.yorijori.order.domain.Times;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.Optional;

/**
 * EVT-001(회원 탈퇴) 처리 및 EVT-007(탈퇴 처리 결과) Outbox 기록.
 *
 * 팀 결정: 회원 탈퇴는 데이터를 바로 지우지 않고 상태로 관리한다. order-service는 사용자 데이터를 보관한 채
 * withdrawal_state로 이 사용자를 탈퇴 상태로 표시하고, 이후 API 요청(WithdrawnUserInterceptor·장바구니 잠금)과
 * EVT-005를 막는다. 보관 기간 이후 파기는 팀 결정 후 추가한다.
 *
 * 처리 단계 (팀 API 명세서 '서비스 간 연동'):
 * 1) payload 검증: requestId·userId·lifecycleKey 누락/형식 오류 시 InvalidEventException(격리)
 * 2) Tx-1 (차단 영속화): requestId·userId·lifecycleKey 결합 검증 → 불일치면 격리,
 *    이미 DONE이면 상태는 되돌리지 않고 마지막 EVT-007(DONE)을 같은 eventId로 다시 보낸다
 *    (identity가 첫 결과를 못 받았을 수 있음), 신규면 BLOCKED 영속화, BLOCKED/FAILED면 같은 작업 이어서 진행.
 *    사용자 잠금(장바구니·결제·저장 조합 잠금 포함)을 잡으므로 진행 중인 결제가 끝난 뒤 기록된다
 * 3) Tx-2 (상태 전환 + EVT-007): 상태 DONE + inbox 기록 + EVT-007(DONE) outbox를 한 트랜잭션으로 커밋.
 *    DONE = "탈퇴 상태 전환 완료" (데이터 삭제 완료가 아님)
 * 4) Tx-2 실패 시 (비일시 오류): 차단은 유지한 채 Tx-3에서 FAILED + 분류 코드만 담은 EVT-007(FAILED) 기록
 *    (이미 DONE이면 되돌리지 않음. DB 일시 장애는 예외를 던져 컨슈머가 재시도)
 */
@Service
public class UserWithdrawnHandler {

    private static final Logger log = LoggerFactory.getLogger(UserWithdrawnHandler.class);

    static final String CONSUMER = "order-service.EVT-001";
    static final String ERR_DATA_INTEGRITY = "DATA_INTEGRITY_ERROR";
    static final String ERR_WITHDRAWAL_FAILED = "WITHDRAWAL_PROCESS_FAILED";

    private enum Stage { PROCEED, ALREADY_DONE }

    private final WithdrawalRepository withdrawal;
    private final InboxRepository inbox;
    private final OutboxRepository outbox;
    private final TransactionTemplate tx;

    public UserWithdrawnHandler(WithdrawalRepository withdrawal, InboxRepository inbox,
                                OutboxRepository outbox, TransactionTemplate tx) {
        this.withdrawal = withdrawal;
        this.inbox = inbox;
        this.outbox = outbox;
        this.tx = tx;
    }

    public void handle(String envelopeEventId, UserWithdrawnEvent event) {
        event.validate();
        String eventId = resolveEventId(envelopeEventId, event.requestId());
        OffsetDateTime withdrawnAt = event.withdrawnTime();

        // Tx-1: 결합 검증 및 수명 차단 영속화 (수신 확인과 상태 전환 완료를 분리)
        Stage stage = tx.execute(status -> {
            withdrawal.lockUser(event.userId());
            Optional<WithdrawalRepository.StateRow> existing = withdrawal.findByRequestId(event.requestId());
            if (existing.isPresent()) {
                WithdrawalRepository.StateRow row = existing.get();
                if (!row.userId().equals(event.userId()) || !row.lifecycleKey().equals(event.lifecycleKey())) {
                    throw new InvalidEventException("requestId·userId·lifecycleKey 결합 불일치: requestId=" + event.requestId());
                }
                if (WithdrawalRepository.STATUS_DONE.equals(row.status())) {
                    inbox.markProcessed(CONSUMER, eventId, "identity-service", event.requestId(), 2L);
                    // identity가 첫 결과를 못 받았을 수 있다: 상태는 되돌리지 않고 EVT-007(DONE)만 같은 eventId로 다시 보낸다
                    outbox.requeueLatest(OutboxRepository.WITHDRAWAL_PROCESSED, event.requestId());
                    return Stage.ALREADY_DONE;
                }
                withdrawal.touch(event.requestId());
                return Stage.PROCEED;
            }
            withdrawal.insertBlocked(event.requestId(), event.userId(), event.lifecycleKey(), withdrawnAt);
            return Stage.PROCEED;
        });

        if (stage == Stage.ALREADY_DONE) {
            log.info("EVT-001 이미 DONE 처리된 요청 → 상태 유지, EVT-007(DONE) 재전송: requestId={}, user={}",
                    event.requestId(), event.userId());
            return;
        }

        // Tx-2: 탈퇴 상태 전환(DONE) + EVT-007(DONE) 커밋. 데이터는 지우지 않는다
        try {
            Boolean done = tx.execute(status -> {
                withdrawal.lockUser(event.userId());
                Optional<WithdrawalRepository.StateRow> current = withdrawal.findByRequestId(event.requestId());
                if (current.isPresent() && WithdrawalRepository.STATUS_DONE.equals(current.get().status())) {
                    return false;
                }
                OffsetDateTime processedAt = Times.now();
                boolean marked = withdrawal.markDone(event.requestId(), processedAt);
                inbox.markProcessed(CONSUMER, eventId, "identity-service", event.requestId(), 2L);
                if (marked) {
                    outbox.withdrawalProcessed(event.requestId(), 2L, WithdrawalRepository.STATUS_DONE, null, processedAt);
                }
                return marked;
            });
            if (Boolean.TRUE.equals(done)) {
                log.info("EVT-001 탈퇴 상태 전환 완료 및 EVT-007(DONE) 적재: requestId={}, user={}",
                        event.requestId(), event.userId());
            }
        } catch (DataAccessResourceFailureException | TransientDataAccessException | RecoverableDataAccessException
                 | TransactionException e) {
            // DB 일시 장애: 차단(BLOCKED)은 유지된 상태이며 컨슈머가 재시도해 이어서 처리한다
            throw e;
        } catch (RuntimeException e) {
            String errorCode = classifyError(e);
            log.error("EVT-001 탈퇴 처리 실패 (차단 유지, EVT-007 FAILED 적재): requestId={}, user={}, errorCode={}",
                    event.requestId(), event.userId(), errorCode, e);
            recordFailure(event.requestId(), event.userId(), errorCode);
        }
    }

    /** Tx-3: 차단을 유지한 채 FAILED 기록 + EVT-007(FAILED) Outbox 적재. 이미 DONE이면 되돌리지 않는다. */
    private void recordFailure(String requestId, String userId, String errorCode) {
        tx.executeWithoutResult(status -> {
            withdrawal.lockUser(userId);
            if (withdrawal.markFailed(requestId, errorCode)) {
                OffsetDateTime processedAt = Times.now();
                outbox.withdrawalProcessed(requestId, 1L, WithdrawalRepository.STATUS_FAILED, errorCode, processedAt);
            }
        });
    }

    private static String classifyError(RuntimeException e) {
        if (e instanceof DataIntegrityViolationException) {
            return ERR_DATA_INTEGRITY;
        }
        return ERR_WITHDRAWAL_FAILED;
    }

    private static String resolveEventId(String envelopeEventId, String requestId) {
        if (envelopeEventId != null && !envelopeEventId.isBlank() && envelopeEventId.length() <= 64) {
            return envelopeEventId.trim();
        }
        return requestId;
    }
}

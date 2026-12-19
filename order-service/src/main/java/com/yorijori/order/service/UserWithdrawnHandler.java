package com.yorijori.order.service;

import com.yorijori.order.domain.InvalidEventException;
import com.yorijori.order.dto.UserWithdrawnEvent;
import com.yorijori.order.repository.InboxRepository;
import com.yorijori.order.repository.OutboxRepository;
import com.yorijori.order.repository.WithdrawalRepository;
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
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * EVT-001(회원 탈퇴) 처리 및 EVT-007(탈퇴 데이터 삭제 결과) Outbox 기록.
 *
 * 처리 단계 (팀 API 명세서 '서비스 간 연동'):
 * 1) payload 검증: requestId·userId·lifecycleKey 누락/형식 오류 시 임의 삭제 없이 InvalidEventException(격리)
 * 2) Tx-1 (차단 영속화): requestId·userId·lifecycleKey 결합 검증 → 불일치면 격리,
 *    이미 DONE이면 무시(되돌리지 않음), 신규면 BLOCKED 영속화, BLOCKED/FAILED면 같은 작업 이어서 진행
 * 3) Tx-2 (삭제 + 검증 + DONE + EVT-007): order-service 사용자 데이터 전체 삭제 → 잔여 0건 검증 →
 *    상태 DONE + inbox 기록 + EVT-007(DONE) outbox를 한 트랜잭션으로 커밋
 * 4) Tx-2 실패 시 (비일시 오류): 차단은 유지한 채 Tx-3에서 FAILED + 분류 코드만 담은 EVT-007(FAILED) 기록
 *    (이미 DONE이면 되돌리지 않음. DB 일시 장애는 예외를 던져 컨슈머가 재시도)
 */
@Service
public class UserWithdrawnHandler {

    private static final Logger log = LoggerFactory.getLogger(UserWithdrawnHandler.class);
    private static final ZoneOffset KST = ZoneOffset.ofHours(9);

    static final String CONSUMER = "order-service.EVT-001";
    static final String ERR_DELETE_VERIFICATION_FAILED = "DELETE_VERIFICATION_FAILED";
    static final String ERR_DATA_INTEGRITY = "DATA_INTEGRITY_ERROR";
    static final String ERR_WITHDRAWAL_DELETE_FAILED = "WITHDRAWAL_DELETE_FAILED";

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

        // Tx-1: 결합 검증 및 수명 차단 영속화 (수신 확인과 삭제 완료를 분리)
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
                    return Stage.ALREADY_DONE;
                }
                withdrawal.touch(event.requestId());
                return Stage.PROCEED;
            }
            withdrawal.insertBlocked(event.requestId(), event.userId(), event.lifecycleKey(), withdrawnAt);
            return Stage.PROCEED;
        });

        if (stage == Stage.ALREADY_DONE) {
            log.info("EVT-001 이미 DONE 처리된 요청 → 무시: requestId={}, user={}", event.requestId(), event.userId());
            return;
        }

        // Tx-2: 로컬 삭제 + 검증 + DONE + EVT-007(DONE) 커밋
        try {
            WithdrawalRepository.DeleteCounts counts = tx.execute(status -> {
                withdrawal.lockUser(event.userId());
                Optional<WithdrawalRepository.StateRow> current = withdrawal.findByRequestId(event.requestId());
                if (current.isPresent() && WithdrawalRepository.STATUS_DONE.equals(current.get().status())) {
                    return null;
                }
                WithdrawalRepository.DeleteCounts deleted = withdrawal.deleteAllUserData(event.userId());
                int remaining = withdrawal.countRemainingUserData(event.userId());
                if (remaining > 0) {
                    throw new DeleteVerificationException(remaining);
                }
                OffsetDateTime processedAt = OffsetDateTime.now(KST).truncatedTo(ChronoUnit.SECONDS);
                boolean marked = withdrawal.markDone(event.requestId(), processedAt);
                inbox.markProcessed(CONSUMER, eventId, "identity-service", event.requestId(), 2L);
                if (marked) {
                    outbox.withdrawalProcessed(event.requestId(), 2L, WithdrawalRepository.STATUS_DONE, null, processedAt);
                }
                return deleted;
            });
            if (counts != null) {
                log.info("EVT-001 탈퇴 삭제 완료 및 EVT-007(DONE) 적재: requestId={}, user={}, deletedRows={}",
                        event.requestId(), event.userId(), counts.total());
            }
        } catch (DataAccessResourceFailureException | TransientDataAccessException | RecoverableDataAccessException
                 | TransactionException e) {
            // DB 일시 장애: 차단(BLOCKED)은 유지된 상태이며 컨슈머가 재시도해 이어서 처리한다
            throw e;
        } catch (RuntimeException e) {
            String errorCode = classifyError(e);
            log.error("EVT-001 탈퇴 삭제 실패 (차단 유지, EVT-007 FAILED 적재): requestId={}, user={}, errorCode={}",
                    event.requestId(), event.userId(), errorCode, e);
            recordFailure(event.requestId(), event.userId(), errorCode);
        }
    }

    /** Tx-3: 차단을 유지한 채 FAILED 기록 + EVT-007(FAILED) Outbox 적재. 이미 DONE이면 되돌리지 않는다. */
    private void recordFailure(String requestId, String userId, String errorCode) {
        tx.executeWithoutResult(status -> {
            withdrawal.lockUser(userId);
            if (withdrawal.markFailed(requestId, errorCode)) {
                OffsetDateTime processedAt = OffsetDateTime.now(KST).truncatedTo(ChronoUnit.SECONDS);
                outbox.withdrawalProcessed(requestId, 1L, WithdrawalRepository.STATUS_FAILED, errorCode, processedAt);
            }
        });
    }

    private static String classifyError(RuntimeException e) {
        if (e instanceof DeleteVerificationException) {
            return ERR_DELETE_VERIFICATION_FAILED;
        }
        if (e instanceof DataIntegrityViolationException) {
            return ERR_DATA_INTEGRITY;
        }
        return ERR_WITHDRAWAL_DELETE_FAILED;
    }

    private static String resolveEventId(String envelopeEventId, String requestId) {
        if (envelopeEventId != null && !envelopeEventId.isBlank() && envelopeEventId.length() <= 64) {
            return envelopeEventId.trim();
        }
        return requestId;
    }

    private static final class DeleteVerificationException extends RuntimeException {
        DeleteVerificationException(int remaining) {
            super("삭제 검증 실패: 남은 사용자 데이터 " + remaining + "건");
        }
    }
}

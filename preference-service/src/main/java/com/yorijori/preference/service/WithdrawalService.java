package com.yorijori.preference.service;

import com.yorijori.common.event.EventEnvelope;
import com.yorijori.common.event.EventInbox;
import com.yorijori.common.event.EventOutbox;
import com.yorijori.common.event.InvalidEventException;
import com.yorijori.preference.dto.UserWithdrawnEvent;
import com.yorijori.preference.repository.OnboardingRepository;
import com.yorijori.preference.repository.WithdrawalRepository;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * EVT-001 회원 탈퇴를 처리하고 EVT-007로 결과를 알린다.
 *
 * <p>차단(BLOCKED)을 먼저 커밋해 뒤 단계가 실패해도 접근을 막는다. LOCAL_DONE은 접근 차단 상태로 바꾸는 일이
 * 끝났다는 뜻이다. 취향 데이터는 지우지 않으며, 보존 기간과 파기는 아직 정하지 않았다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WithdrawalService {
    /** inbox_event의 키라서 바꾸면 이미 처리한 이벤트를 다시 처리한다. */
    public static final String CONSUMER_NAME = "preference-service.EVT-001";
    public static final String SOURCE_SERVICE = "identity-service";

    private static final String RESULT = "WithdrawalProcessed";
    private static final long FAILED_REVISION = 1;
    private static final long DONE_REVISION = 2;

    private final OnboardingRepository users;
    private final WithdrawalRepository withdrawals;
    private final EventInbox inbox;
    private final EventOutbox outbox;
    private final TransactionTemplate transactions;

    private record Result(String requestId, String serviceName, String status, String errorCode, String processedAt) {}

    public void handle(EventEnvelope event) {
        var request = UserWithdrawnEvent.from(event);
        if (locked(request, () -> block(event, request))) return;
        try {
            locked(request, () -> complete(event, request));
        } catch (TransientDataAccessException e) {
            throw e; // 장애가 풀리면 BLOCKED에서 이어서 처리한다.
        } catch (RuntimeException e) {
            fail(request, e);
        }
    }

    /** @return 이미 끝난 요청이면 true */
    private boolean block(EventEnvelope event, UserWithdrawnEvent request) {
        var related = withdrawals.related(request);
        if (related.stream().anyMatch(o -> !o.request().equals(request))) {
            throw new InvalidEventException("기존 탈퇴 기록과 requestId·userId·lifecycleKey 불일치");
        }
        if (related.isEmpty()) {
            withdrawals.block(request);
            return false;
        }
        if (!related.get(0).done()) return false;
        // Identity가 결과를 받지 못해 다시 보냈을 수 있다. 상태는 두고 같은 결과만 다시 보낸다.
        inbox.markProcessed(CONSUMER_NAME, SOURCE_SERVICE, event);
        outbox.requeueLatest(RESULT, request.requestId());
        return true;
    }

    private boolean complete(EventEnvelope event, UserWithdrawnEvent request) {
        // 두 태스크가 같은 이벤트를 처리하면 먼저 끝낸 쪽만 결과를 남긴다.
        withdrawals.complete(request.requestId()).ifPresent(at -> append(request, DONE_REVISION, "DONE", null, at));
        inbox.markProcessed(CONSUMER_NAME, SOURCE_SERVICE, event);
        return true;
    }

    /** inbox에 남기지 않는다. Identity가 같은 eventId로 다시 보내면 BLOCKED에서 이어서 처리한다. */
    private void fail(UserWithdrawnEvent request, RuntimeException cause) {
        String code = cause instanceof DataIntegrityViolationException
                ? "DATA_INTEGRITY_ERROR" : "WITHDRAWAL_PROCESS_FAILED";
        // DB 예외 메시지에는 행의 값이 들어갈 수 있어 종류만 남긴다.
        log.error("탈퇴 처리 실패, 차단은 유지: requestId={}, errorCode={}, 원인={}",
                request.requestId(), code, cause.getClass().getSimpleName());
        locked(request, () -> {
            // 커밋 결과를 받지 못한 경우 실제로는 끝났을 수 있다.
            if (withdrawals.blocked(request.requestId())) {
                append(request, FAILED_REVISION, "FAILED", code, OffsetDateTime.now(ZoneOffset.UTC));
            }
            return true;
        });
    }

    private void append(UserWithdrawnEvent request, long revision, String status, String errorCode, OffsetDateTime at) {
        outbox.append(RESULT, "withdrawal_request", request.requestId(), revision, "evt-007.v1", at,
                new Result(request.requestId(), "preference-service", status, errorCode, at.toInstant().toString()));
    }

    /** 온보딩·행동 저장·초기화·재구축과 같은 사용자 행을 잠근다. 행이 없으면 만들어 첫 저장과도 줄을 세운다. */
    private boolean locked(UserWithdrawnEvent request, Supplier<Boolean> work) {
        try {
            return Boolean.TRUE.equals(transactions.execute(tx -> {
                users.lockUser(request.userId());
                return work.get();
            }));
        } catch (RuntimeException e) {
            // lock_timeout처럼 비일시적으로 번역되는 장애도 구독 모듈이 횟수 제한 없이 재시도하게 한다.
            if (outage(e)) throw new TransientDataAccessResourceException("탈퇴 처리 중 DB 장애", e);
            throw e;
        }
    }

    private static boolean outage(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof TransientDataAccessException || cause instanceof RecoverableDataAccessException
                    || cause instanceof DataAccessResourceFailureException
                    || cause instanceof CannotCreateTransactionException
                    || cause instanceof TransactionTimedOutException) return true;
            // 08 연결, 40 직렬화·교착, 53 자원 부족, 57 관리자 중단, 58 시스템 오류, 55P03 잠금 대기 초과
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().matches("(08|40|53|57|58).*|55P03")) return true;
        }
        return false;
    }
}

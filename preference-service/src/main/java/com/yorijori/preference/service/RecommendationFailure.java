package com.yorijori.preference.service;

import static com.yorijori.preference.exception.SwipeErrorCode.*;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.preference.exception.OnboardingErrorCode;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.TransactionException;

/** 재계산이 중단된 단계와 원인을 재시도 여부로 바꾼다. 같은 오류 코드도 단계에 따라 의미가 다르다. */
class RecommendationFailure extends BusinessException {
    enum Phase { READ, CALCULATE, PUBLISH }

    enum Kind {
        /** 표시 조회·추천판 교체·DB 잠금처럼 잠시 뒤 풀릴 수 있다. */
        TRANSIENT(true),
        /** 계산 제한 시간을 넘겼다. */
        TIMEOUT(true),
        /** 계산하는 동안 사용자 상태나 추천판이 바뀌었다. 최신 상태로 다시 계산한다. */
        STALE(true),
        /** 안전 정보 미확인, 탈퇴, 결함 등 다시 계산해도 같은 결과다. */
        PERMANENT(false);

        final boolean retryable;

        Kind(boolean retryable) { this.retryable = retryable; }
    }

    private final Kind kind;

    RecommendationFailure(Kind kind, RuntimeException cause) {
        super(CARDS_NOT_READY,null,cause);
        this.kind = kind;
    }

    Kind kind() { return kind; }

    static Kind classify(Phase phase, RuntimeException e) {
        if (e instanceof RecommendationFailure known) return known.kind;
        if (e instanceof BusinessException business) {
            var code = business.getErrorCode();
            if (code==OnboardingErrorCode.SAVE_RESULT_UNKNOWN) return Kind.TRANSIENT;
            // 읽기 단계에서 막힌 상태는 다른 명령이 바꾸기 전에는 그대로다.
            if (phase==Phase.READ) return Kind.PERMANENT;
            if (code==STALE_REVISION || code==STALE_SCOPE || code==STALE_EPOCH) return Kind.STALE;
            // 발행 단계의 미준비는 계산에 쓴 추천판·상품·안전 조건이 그 사이 바뀐 경우다.
            if (code==CARDS_NOT_READY) return phase==Phase.PUBLISH ? Kind.STALE : Kind.TRANSIENT;
            return Kind.PERMANENT;
        }
        return e instanceof TransientDataAccessException || e instanceof RecoverableDataAccessException
                || e instanceof DataAccessResourceFailureException || e instanceof TransactionException
                ? Kind.TRANSIENT : Kind.PERMANENT;
    }
}

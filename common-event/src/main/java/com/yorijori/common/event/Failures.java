package com.yorijori.common.event;

import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;
import tools.jackson.core.JacksonException;

/** 실패를 나눈다: 장애(풀릴 때까지 재시도) / 고칠 수 없음(바로 격리) / 그 밖(정한 횟수만 재시도). */
final class Failures {

    private Failures() {
    }

    /** DB · Redis 장애. 풀리면 처리할 수 있으므로 횟수를 세지 않는다. */
    static boolean isOutage(Throwable e) {
        return e instanceof DataAccessResourceFailureException // RedisConnectionFailureException 포함
                || e instanceof TransientDataAccessException
                || e instanceof RecoverableDataAccessException
                || e instanceof RedisSystemException
                || e instanceof CannotCreateTransactionException
                || e instanceof TransactionTimedOutException;
    }

    /** 몇 번을 해도 같은 결과인 것. 중복 키는 동시에 들어온 요청 때문일 수 있어 뺀다. */
    static boolean isPermanent(Throwable e) {
        return e instanceof InvalidEventException
                || e instanceof JacksonException
                || (e instanceof DataIntegrityViolationException && !(e instanceof DuplicateKeyException));
    }

    /** 로그와 격리 스트림에 남길 요약. DB 오류 메시지에는 행의 값이 들어갈 수 있어, 우리가 쓴 메시지가 아니면 종류와 위치만 남긴다. */
    static String summary(Throwable e) {
        if (e instanceof InvalidEventException) {
            return e.getMessage();
        }
        Throwable root = NestedExceptionUtils.getMostSpecificCause(e);
        StackTraceElement[] trace = root.getStackTrace();
        return e.getClass().getSimpleName() + " ← " + root.getClass().getName()
                + (trace.length == 0 ? "" : " at " + trace[0]);
    }
}

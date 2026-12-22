package com.yorijori.preference.onboarding;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Service
class OnboardingService {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    record Status(boolean onboardingCompleted, Instant completedAt) {}

    private final OnboardingCatalog catalog;
    private final OnboardingRepository repository;
    private final TransactionTemplate transactions;
    private final Optional<AccountDirectory> accounts;

    OnboardingService(OnboardingCatalog catalog, OnboardingRepository repository,
                      TransactionTemplate transactions, Optional<AccountDirectory> accounts) {
        this.catalog = catalog;
        this.repository = repository;
        this.transactions = transactions;
        this.accounts = accounts;
    }

    void complete(String userId, UUID key, OnboardingRequest request) {
        String hash = requestHash(request);
        try {
            transactions.executeWithoutResult(tx -> {
                long epoch = repository.lockUser(userId);
                if (repository.withdrawn(userId)) {
                    throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
                }
                // 성공한 키는 이후 설문이나 사전이 바뀌어도 원래 결과를 재확인한다.
                var receipt = repository.receipt(userId, key);
                if (receipt.isPresent()) {
                    if (!hash.equals(receipt.get())) {
                        throw new BusinessException(CommonErrorCode.COMMAND_PAYLOAD_MISMATCH);
                    }
                    return;
                }
                var constraints = request.validate(catalog);
                repository.save(userId, key, hash, epoch, request, constraints);
            });
        } catch (TransactionException | TransientDataAccessException | DataAccessResourceFailureException e) {
            throw new BusinessException(OnboardingError.SAVE_RESULT_UNKNOWN);
        } catch (DataAccessException e) {
            // PostgreSQL lock_timeout은 JDBC에서 비일시적 예외로 번역되기도 한다.
            if (e.getMostSpecificCause() instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
                throw new BusinessException(OnboardingError.SAVE_RESULT_UNKNOWN);
            }
            // DB 예외에 직접 입력 원문이 포함될 수 있어 공통 로그로 넘기지 않는다.
            throw new BusinessException(OnboardingError.SAVE_FAILED);
        }
    }

    Status status(String userId) {
        try {
            if (repository.withdrawn(userId)) {
                throw new BusinessException(OnboardingError.USER_NOT_FOUND);
            }
            var completed = repository.completedAt(userId);
            if (completed.isPresent()) {
                return new Status(true, completed.get());
            }
        } catch (DataAccessException | TransactionException e) {
            throw new BusinessException(OnboardingError.PROFILE_READ_UNAVAILABLE);
        }
        // 로컬 기록이 없다는 사실만으로 신규 회원인지 미가입자인지 판정할 수 없다.
        var directory = accounts.orElseThrow(() -> new BusinessException(OnboardingError.PROFILE_READ_UNAVAILABLE));
        boolean exists;
        try {
            exists = directory.exists(userId);
        } catch (RuntimeException e) {
            throw new BusinessException(OnboardingError.PROFILE_READ_UNAVAILABLE);
        }
        if (!exists) {
            throw new BusinessException(OnboardingError.USER_NOT_FOUND);
        }
        return new Status(false, null);
    }

    private String requestHash(OnboardingRequest request) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            // 고정 필드의 레코드로 직렬화해 객체 키 순서만 정규화한다.
            byte[] payload = JSON.writeValueAsBytes(List.of("PREF-003", request));
            return HexFormat.of().formatHex(digest.digest(payload));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

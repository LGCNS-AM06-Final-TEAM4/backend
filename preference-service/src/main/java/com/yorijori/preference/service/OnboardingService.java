package com.yorijori.preference.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.dto.OnboardingRequest;
import com.yorijori.preference.dto.OnboardingStatusResponse;
import com.yorijori.preference.exception.OnboardingErrorCode;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import com.yorijori.preference.repository.OnboardingRepository;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Service
public class OnboardingService {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final OnboardingValidator validator;
    private final OnboardingRepository repository;
    private final CatalogReplicaRepository replicas;
    private final IngredientSettlement ingredients;
    private final TransactionTemplate transactions;

    OnboardingService(OnboardingValidator validator, OnboardingRepository repository,
                      CatalogReplicaRepository replicas, IngredientSettlement ingredients,
                      TransactionTemplate transactions) {
        this.ingredients = ingredients;
        this.replicas = replicas;
        this.validator = validator;
        this.repository = repository;
        this.transactions = transactions;
    }

    public void complete(String userId, UUID key, OnboardingRequest request) {
        String hash = requestHash(List.of("PREF-003", request));
        write(() -> {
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
                return null;
            }
            var constraints = validator.validate(request);
            replicas.holdCurrent();
            repository.save(userId, key, hash, epoch, OnboardingCatalog.VERSION, request, constraints);
            ingredients.settle(userId, epoch);
            return null;
        });
    }

    <T> T write(java.util.function.Supplier<T> work) {
        try {
            return transactions.execute(tx -> work.get());
        } catch (TransactionException | TransientDataAccessException | DataAccessResourceFailureException e) {
            throw new BusinessException(OnboardingErrorCode.SAVE_RESULT_UNKNOWN);
        } catch (DataAccessException e) {
            // PostgreSQL lock_timeout은 JDBC에서 비일시적 예외로 번역되기도 한다.
            if (e.getMostSpecificCause() instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
                throw new BusinessException(OnboardingErrorCode.SAVE_RESULT_UNKNOWN);
            }
            // DB 예외에 직접 입력 원문이 포함될 수 있어 공통 로그로 넘기지 않는다.
            throw new BusinessException(OnboardingErrorCode.SAVE_FAILED);
        }
    }

    public OnboardingStatusResponse status(String userId) {
        try {
            if (repository.withdrawn(userId)) {
                throw new BusinessException(OnboardingErrorCode.USER_NOT_FOUND);
            }
            // 로그인 중 Identity가 확인한 계정이다. 완료 기록이 없으면 역호출 없이 미완료로 응답한다.
            var completed = repository.completedAt(userId);
            return new OnboardingStatusResponse(completed.isPresent(), completed.orElse(null));
        } catch (DataAccessException | TransactionException e) {
            throw new BusinessException(OnboardingErrorCode.PROFILE_READ_UNAVAILABLE);
        }
    }

    static String requestHash(List<?> fields) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            // 고정 필드의 레코드로 직렬화해 객체 키 순서만 정규화한다.
            byte[] payload = JSON.writeValueAsBytes(fields);
            return HexFormat.of().formatHex(digest.digest(payload));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

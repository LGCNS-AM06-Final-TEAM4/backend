package com.yorijori.identity.service;

import com.yorijori.common.event.EventEnvelope;
import com.yorijori.common.event.EventInbox;
import com.yorijori.common.event.InvalidEventException;
import com.yorijori.identity.config.WithdrawalProperties;
import com.yorijori.identity.domain.WithdrawalAck;
import com.yorijori.identity.domain.WithdrawalAckStatus;
import com.yorijori.identity.domain.WithdrawalTask;
import com.yorijori.identity.repository.WithdrawalAckRepository;
import com.yorijori.identity.repository.WithdrawalTaskRepository;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 서비스별 탈퇴 처리 결과를 withdrawal_ack에 기록하고, 모두 끝나면 탈퇴 요청을 완료합니다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class WithdrawalResultService {

    /** inbox_event의 키라서 바꾸면 이미 처리한 이벤트를 다시 처리합니다. */
    public static final String CONSUMER_NAME = "identity-service.EVT-007";

    /** EVT-001을 받아 결과를 보내야 하는 서비스 */
    static final Set<String> PARTICIPANTS = Set.of("preference-service", "catalog-service", "combination-service",
            "order-service", "community-service");
    /** 프로필 사진 삭제는 이 서비스가 직접 하고 같은 표에 기록합니다. */
    static final String SELF = "identity-service";
    static final String IMAGE_DELETE_FAILED = "PROFILE_IMAGE_DELETE_FAILED";

    private static final Pattern ERROR_CODE = Pattern.compile("[A-Za-z0-9_.-]{1,100}");

    private final WithdrawalTaskRepository tasks;
    private final WithdrawalAckRepository acks;
    private final EventInbox inbox;
    private final JsonMapper json;
    private final WithdrawalProperties properties;

    /** EVT-007 */
    @Transactional
    public void apply(EventEnvelope event) {
        WithdrawalProcessed result = json.readValue(event.payload(), WithdrawalProcessed.class);
        Instant processedAt = result.validate();
        if (!inbox.markProcessed(CONSUMER_NAME, result.serviceName(), event)) {
            return;
        }
        WithdrawalTask task = tasks.findByRequestId(result.requestId())
                .orElseThrow(() -> new InvalidEventException("모르는 requestId"));
        boolean done = result.status().equals(WithdrawalAckStatus.DONE.name());
        record(task, result.serviceName(), done, result.errorCode(), processedAt);
    }

    @Transactional
    public void recordImageDelete(String requestId, boolean deleted) {
        WithdrawalTask task = tasks.findByRequestId(requestId).orElseThrow();
        record(task, SELF, deleted, IMAGE_DELETE_FAILED, Instant.now());
    }

    private void record(WithdrawalTask task, String serviceName, boolean done, String errorCode, Instant processedAt) {
        String requestId = task.getRequestId();
        WithdrawalAck ack = acks.findById(new WithdrawalAck.Id(requestId, serviceName))
                .orElseGet(() -> acks.save(new WithdrawalAck(requestId, serviceName)));
        if (done) {
            ack.done(processedAt);
        } else {
            ack.fail(errorCode, processedAt, Instant.now(), properties.retryDelays());
            if (ack.isGivenUp()) {
                logGivenUp(ack);
            } else if (!ack.isDone()) {
                log.warn("탈퇴 처리 실패, 다시 시도 예정: requestId={}, service={}, errorCode={}, nextRetryAt={}",
                        requestId, serviceName, errorCode, ack.getNextRetryAt());
            }
        }
        refresh(task);
    }

    void refresh(WithdrawalTask task) {
        task.refreshStatus(acks.findByRequestId(task.getRequestId()), PARTICIPANTS, Instant.now());
    }

    static void logGivenUp(WithdrawalAck ack) {
        log.error("탈퇴 처리 재시도를 모두 실패함. 원인을 고친 뒤 다시 시도해야 함: requestId={}, service={}, errorCode={}, 재시도={}회",
                ack.getId().requestId(), ack.getServiceName(), ack.getErrorCode(), ack.getRetryCount());
    }

    private record WithdrawalProcessed(String requestId, String serviceName, String status, String errorCode,
                                       String processedAt) {

        /** 예외 메시지는 로그와 격리 스트림에 남으므로 받은 값을 넣지 않습니다. */
        Instant validate() {
            if (requestId == null) {
                throw new InvalidEventException("requestId 없음");
            }
            if (serviceName == null || !PARTICIPANTS.contains(serviceName)) {
                throw new InvalidEventException("모르는 serviceName");
            }
            if (!WithdrawalAckStatus.DONE.name().equals(status) && !WithdrawalAckStatus.FAILED.name().equals(status)) {
                throw new InvalidEventException("status는 DONE이나 FAILED여야 함");
            }
            if (errorCode != null && !ERROR_CODE.matcher(errorCode).matches()) {
                throw new InvalidEventException("errorCode 형식 오류");
            }
            try {
                return OffsetDateTime.parse(processedAt == null ? "" : processedAt).toInstant();
            } catch (DateTimeException e) {
                throw new InvalidEventException("processedAt 형식 오류");
            }
        }
    }
}

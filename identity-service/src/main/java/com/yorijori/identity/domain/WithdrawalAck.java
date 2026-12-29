package com.yorijori.identity.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 탈퇴 요청 하나에 대한 서비스별 처리 결과. 끝나지 않은 결과의 재시도 일정도 가집니다. */
@Entity
@Table(name = "withdrawal_ack")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class WithdrawalAck {

    @EmbeddedId
    private Id id;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private WithdrawalAckStatus status;

    @Column(name = "processed_at")
    private Instant processedAt;

    @Column(name = "error_code", length = 100)
    private String errorCode;

    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    /** 다음에 다시 시도할 시각. null이면 끝났거나 더 시도하지 않습니다. */
    @Column(name = "next_retry_at")
    private Instant nextRetryAt;

    public WithdrawalAck(String requestId, String serviceName) {
        this.id = new Id(requestId, serviceName);
        this.status = WithdrawalAckStatus.PENDING;
    }

    public void scheduleFirstRetry(Instant now, List<Duration> retryDelays) {
        this.nextRetryAt = now.plus(retryDelays.get(0));
    }

    public void done(Instant processedAt) {
        this.status = WithdrawalAckStatus.DONE;
        this.processedAt = processedAt;
        this.errorCode = null;
        this.nextRetryAt = null;
    }

    /** 이미 끝난 결과는 늦게 온 실패로 되돌리지 않습니다. */
    public void fail(String errorCode, Instant processedAt, Instant now, List<Duration> retryDelays) {
        if (isDone()) {
            return;
        }
        this.status = WithdrawalAckStatus.FAILED;
        this.processedAt = processedAt;
        this.errorCode = errorCode;
        if (retryCount >= retryDelays.size()) {
            this.nextRetryAt = null;
        } else if (nextRetryAt == null) {
            scheduleFirstRetry(now, retryDelays);
        }
    }

    public boolean isRetryDue(Instant now) {
        return nextRetryAt != null && !nextRetryAt.isAfter(now);
    }

    /** @return 횟수를 다 써서 더 시도하지 않으면 false */
    public boolean startRetry(Instant now, List<Duration> retryDelays) {
        if (retryCount >= retryDelays.size()) {
            this.nextRetryAt = null;
            return false;
        }
        this.retryCount++;
        // 답이 오지 않을 수도 있으므로 다음 시각을 미리 정합니다. 마지막 재시도의 답은 마지막 간격만큼 기다립니다.
        this.nextRetryAt = now.plus(retryDelays.get(Math.min(retryCount, retryDelays.size() - 1)));
        return true;
    }

    public boolean isDone() {
        return status == WithdrawalAckStatus.DONE;
    }

    public boolean isGivenUp() {
        return !isDone() && nextRetryAt == null;
    }

    public String getServiceName() {
        return id.serviceName();
    }

    @Embeddable
    public record Id(
            @Column(name = "request_id", nullable = false, length = 64) String requestId,
            @Column(name = "service_name", nullable = false, length = 30) String serviceName) {
    }
}

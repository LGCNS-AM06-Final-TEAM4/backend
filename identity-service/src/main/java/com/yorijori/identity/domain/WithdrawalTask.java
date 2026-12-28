package com.yorijori.identity.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

/** 회원 탈퇴 요청. 서비스별 처리 결과(EVT-007)가 모두 모이면 완료됩니다. */
@Entity
@Table(name = "withdrawal_task")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class WithdrawalTask {

    @Id
    @UuidGenerator
    @Column(name = "request_id", length = 64)
    private String requestId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private UserAccount user;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private WithdrawalTaskStatus status;

    @Column(name = "requested_at", nullable = false, updatable = false)
    private Instant requestedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    public WithdrawalTask(UserAccount user, Instant requestedAt) {
        this.user = user;
        this.status = WithdrawalTaskStatus.PENDING;
        this.requestedAt = requestedAt;
    }

    /** @param participants 결과를 보내야 하는 서비스. 아직 결과가 없으면 끝나지 않은 것으로 봅니다 */
    public void refreshStatus(Collection<WithdrawalAck> acks, Set<String> participants, Instant now) {
        Set<String> done = acks.stream().filter(WithdrawalAck::isDone).map(WithdrawalAck::getServiceName)
                .collect(Collectors.toSet());
        if (done.size() == acks.size() && done.containsAll(participants)) {
            if (status != WithdrawalTaskStatus.COMPLETED) {
                this.status = WithdrawalTaskStatus.COMPLETED;
                this.completedAt = now;
            }
            return;
        }
        this.status = acks.stream().anyMatch(WithdrawalAck::isGivenUp)
                ? WithdrawalTaskStatus.FAILED : WithdrawalTaskStatus.PENDING;
    }
}

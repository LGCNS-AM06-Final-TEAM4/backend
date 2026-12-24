package com.yorijori.order.service;

import com.yorijori.order.domain.InvalidEventException;
import com.yorijori.order.dto.UserWithdrawnEvent;
import com.yorijori.order.repository.InboxRepository;
import com.yorijori.order.repository.OutboxRepository;
import com.yorijori.order.repository.WithdrawalRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserWithdrawnHandlerTest {

    private WithdrawalRepository withdrawal;
    private InboxRepository inbox;
    private OutboxRepository outbox;
    private UserWithdrawnHandler handler;

    @BeforeEach
    void setUp() {
        withdrawal = mock(WithdrawalRepository.class);
        inbox = mock(InboxRepository.class);
        outbox = mock(OutboxRepository.class);

        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        doAnswer(inv -> {
            Consumer<TransactionStatus> cb = inv.getArgument(0);
            cb.accept(mock(TransactionStatus.class));
            return null;
        }).when(tx).executeWithoutResult(any());

        handler = new UserWithdrawnHandler(withdrawal, inbox, outbox, tx);
    }

    @Test
    void persistsBlockKeepsDataAndEmitsDoneOutbox() {
        UserWithdrawnEvent event = new UserWithdrawnEvent(
                "wd_1", "user_99", "2026-12-19T14:40:00+09:00", "life_abc");

        when(withdrawal.findByRequestId("wd_1"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new WithdrawalRepository.StateRow("wd_1", "user_99", "life_abc", "BLOCKED", null)));
        when(withdrawal.markDone(eq("wd_1"), any(OffsetDateTime.class))).thenReturn(true);

        handler.handle("evt_wd_1", event);

        // 팀 결정: 탈퇴는 상태로 관리하고 데이터는 지우지 않는다 (WithdrawalRepository에 삭제 메서드가 없다)
        verify(withdrawal).insertBlocked(eq("wd_1"), eq("user_99"), eq("life_abc"), any(OffsetDateTime.class));
        verify(withdrawal).markDone(eq("wd_1"), any(OffsetDateTime.class));
        verify(inbox).markProcessed(UserWithdrawnHandler.CONSUMER, "evt_wd_1", "identity-service", "wd_1", 2L);
        verify(outbox).withdrawalProcessed(eq("wd_1"), eq(2L), eq("DONE"), isNull(), any(OffsetDateTime.class));
    }

    @Test
    void isolatesMissingLifecycleKeyWithoutChangingState() {
        UserWithdrawnEvent bad = new UserWithdrawnEvent("wd_2", "user_99", "2026-12-19T14:40:00+09:00", "  ");

        assertThatThrownBy(() -> handler.handle("evt_wd_2", bad))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("lifecycleKey");

        verify(withdrawal, never()).insertBlocked(any(), any(), any(), any());
        verify(withdrawal, never()).markDone(any(), any());
        verify(outbox, never()).withdrawalProcessed(any(), anyLong(), any(), any(), any());
    }

    @Test
    void isolatesMismatchedLifecycleKeyWithoutChangingState() {
        UserWithdrawnEvent event = new UserWithdrawnEvent(
                "wd_1", "user_99", "2026-12-19T14:40:00+09:00", "life_DIFFERENT");
        when(withdrawal.findByRequestId("wd_1"))
                .thenReturn(Optional.of(new WithdrawalRepository.StateRow("wd_1", "user_99", "life_ORIGINAL", "BLOCKED", null)));

        assertThatThrownBy(() -> handler.handle("evt_wd_mismatch", event))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("불일치");

        verify(withdrawal, never()).markDone(any(), any());
        verify(outbox, never()).withdrawalProcessed(any(), anyLong(), any(), any(), any());
    }

    @Test
    void alreadyDoneRequestResendsSameDoneResultAndNeverReverts() {
        UserWithdrawnEvent event = new UserWithdrawnEvent(
                "wd_1", "user_99", "2026-12-19T14:40:00+09:00", "life_abc");
        when(withdrawal.findByRequestId("wd_1"))
                .thenReturn(Optional.of(new WithdrawalRepository.StateRow("wd_1", "user_99", "life_abc", "DONE", null)));

        handler.handle("evt_wd_dup", event);

        verify(withdrawal, never()).markDone(any(), any());
        verify(withdrawal, never()).markFailed(any(), any());
        // 새 결과를 만들지 않고, 이미 보낸 EVT-007(DONE)을 같은 eventId로 다시 발행 대기로 돌린다
        verify(outbox, never()).withdrawalProcessed(any(), anyLong(), any(), any(), any());
        verify(outbox).requeueLatest(OutboxRepository.WITHDRAWAL_PROCESSED, "wd_1");
    }

    @Test
    void emitsFailedWithClassificationCodeOnlyWhenStateChangeFails() {
        UserWithdrawnEvent event = new UserWithdrawnEvent(
                "wd_3", "user_99", "2026-12-19T14:40:00+09:00", "life_xyz");
        when(withdrawal.findByRequestId("wd_3"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new WithdrawalRepository.StateRow("wd_3", "user_99", "life_xyz", "BLOCKED", null)));
        when(withdrawal.markDone(eq("wd_3"), any(OffsetDateTime.class)))
                .thenThrow(new DataIntegrityViolationException("boom"));
        when(withdrawal.markFailed("wd_3", UserWithdrawnHandler.ERR_DATA_INTEGRITY)).thenReturn(true);

        handler.handle("evt_wd_3", event);

        verify(withdrawal).insertBlocked(eq("wd_3"), eq("user_99"), eq("life_xyz"), any(OffsetDateTime.class));
        verify(withdrawal).markFailed("wd_3", UserWithdrawnHandler.ERR_DATA_INTEGRITY);
        verify(outbox).withdrawalProcessed(eq("wd_3"), eq(1L), eq("FAILED"),
                eq(UserWithdrawnHandler.ERR_DATA_INTEGRITY), any(OffsetDateTime.class));
        verify(outbox, never()).withdrawalProcessed(any(), eq(2L), eq("DONE"), any(), any());
    }

    @Test
    void continuesSameFailedRequestOnRetry() {
        UserWithdrawnEvent event = new UserWithdrawnEvent(
                "wd_3", "user_99", "2026-12-19T14:40:00+09:00", "life_xyz");
        when(withdrawal.findByRequestId("wd_3"))
                .thenReturn(Optional.of(new WithdrawalRepository.StateRow("wd_3", "user_99", "life_xyz", "FAILED", "DATA_INTEGRITY_ERROR")))
                .thenReturn(Optional.of(new WithdrawalRepository.StateRow("wd_3", "user_99", "life_xyz", "FAILED", "DATA_INTEGRITY_ERROR")));
        when(withdrawal.markDone(eq("wd_3"), any(OffsetDateTime.class))).thenReturn(true);

        handler.handle("evt_wd_3_retry", event);

        verify(withdrawal, never()).insertBlocked(any(), any(), any(), any());
        verify(withdrawal).touch("wd_3");
        verify(withdrawal).markDone(eq("wd_3"), any(OffsetDateTime.class));
        verify(outbox).withdrawalProcessed(eq("wd_3"), eq(2L), eq("DONE"), isNull(), any(OffsetDateTime.class));
    }
}

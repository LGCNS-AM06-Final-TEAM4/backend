package com.yorijori.order.service;

import com.yorijori.order.domain.InvalidEventException;
import com.yorijori.order.dto.UserWithdrawnEvent;
import com.yorijori.order.repository.InboxRepository;
import com.yorijori.order.repository.OutboxRepository;
import com.yorijori.order.repository.WithdrawalRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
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
    void persistsBlockDeletesDataAndEmitsDoneOutbox() {
        UserWithdrawnEvent event = new UserWithdrawnEvent(
                "wd_1", "user_99", "2026-12-19T14:40:00+09:00", "life_abc");

        when(withdrawal.findByRequestId("wd_1"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new WithdrawalRepository.StateRow("wd_1", "user_99", "life_abc", "BLOCKED", null)));
        when(withdrawal.deleteAllUserData("user_99"))
                .thenReturn(new WithdrawalRepository.DeleteCounts(2, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
        when(withdrawal.countRemainingUserData("user_99")).thenReturn(0);
        when(withdrawal.markDone(eq("wd_1"), any(OffsetDateTime.class))).thenReturn(true);

        handler.handle("evt_wd_1", event);

        verify(withdrawal).insertBlocked(eq("wd_1"), eq("user_99"), eq("life_abc"), any(OffsetDateTime.class));
        verify(withdrawal).deleteAllUserData("user_99");
        verify(withdrawal).countRemainingUserData("user_99");
        verify(withdrawal).markDone(eq("wd_1"), any(OffsetDateTime.class));
        verify(inbox).markProcessed(UserWithdrawnHandler.CONSUMER, "evt_wd_1", "identity-service", "wd_1", 2L);
        verify(outbox).withdrawalProcessed(eq("wd_1"), eq(2L), eq("DONE"), isNull(), any(OffsetDateTime.class));
    }

    @Test
    void isolatesMissingLifecycleKeyWithoutDeletingAnything() {
        UserWithdrawnEvent bad = new UserWithdrawnEvent("wd_2", "user_99", "2026-12-19T14:40:00+09:00", "  ");

        assertThatThrownBy(() -> handler.handle("evt_wd_2", bad))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("lifecycleKey");

        verify(withdrawal, never()).insertBlocked(any(), any(), any(), any());
        verify(withdrawal, never()).deleteAllUserData(any());
        verify(outbox, never()).withdrawalProcessed(any(), anyLong(), any(), any(), any());
    }

    @Test
    void isolatesMismatchedLifecycleKeyWithoutDeletingAnything() {
        UserWithdrawnEvent event = new UserWithdrawnEvent(
                "wd_1", "user_99", "2026-12-19T14:40:00+09:00", "life_DIFFERENT");
        when(withdrawal.findByRequestId("wd_1"))
                .thenReturn(Optional.of(new WithdrawalRepository.StateRow("wd_1", "user_99", "life_ORIGINAL", "BLOCKED", null)));

        assertThatThrownBy(() -> handler.handle("evt_wd_mismatch", event))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("불일치");

        verify(withdrawal, never()).deleteAllUserData(any());
        verify(outbox, never()).withdrawalProcessed(any(), anyLong(), any(), any(), any());
    }

    @Test
    void ignoresDuplicateRequestAlreadyDoneAndNeverReverts() {
        UserWithdrawnEvent event = new UserWithdrawnEvent(
                "wd_1", "user_99", "2026-12-19T14:40:00+09:00", "life_abc");
        when(withdrawal.findByRequestId("wd_1"))
                .thenReturn(Optional.of(new WithdrawalRepository.StateRow("wd_1", "user_99", "life_abc", "DONE", null)));

        handler.handle("evt_wd_dup", event);

        verify(withdrawal, never()).deleteAllUserData(any());
        verify(withdrawal, never()).markFailed(any(), any());
        verify(outbox, never()).withdrawalProcessed(any(), anyLong(), any(), any(), any());
    }

    @Test
    void emitsFailedWithClassificationCodeOnlyWhenVerificationFails() {
        UserWithdrawnEvent event = new UserWithdrawnEvent(
                "wd_3", "user_99", "2026-12-19T14:40:00+09:00", "life_xyz");
        when(withdrawal.findByRequestId("wd_3"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new WithdrawalRepository.StateRow("wd_3", "user_99", "life_xyz", "BLOCKED", null)));
        when(withdrawal.deleteAllUserData("user_99"))
                .thenReturn(new WithdrawalRepository.DeleteCounts(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
        when(withdrawal.countRemainingUserData("user_99")).thenReturn(1);
        when(withdrawal.markFailed("wd_3", UserWithdrawnHandler.ERR_DELETE_VERIFICATION_FAILED)).thenReturn(true);

        handler.handle("evt_wd_3", event);

        verify(withdrawal).insertBlocked(eq("wd_3"), eq("user_99"), eq("life_xyz"), any(OffsetDateTime.class));
        verify(withdrawal).markFailed("wd_3", UserWithdrawnHandler.ERR_DELETE_VERIFICATION_FAILED);
        verify(outbox).withdrawalProcessed(eq("wd_3"), eq(1L), eq("FAILED"),
                eq(UserWithdrawnHandler.ERR_DELETE_VERIFICATION_FAILED), any(OffsetDateTime.class));
        verify(withdrawal, never()).markDone(anyString(), any());
    }

    @Test
    void continuesSameFailedRequestOnRetry() {
        UserWithdrawnEvent event = new UserWithdrawnEvent(
                "wd_3", "user_99", "2026-12-19T14:40:00+09:00", "life_xyz");
        when(withdrawal.findByRequestId("wd_3"))
                .thenReturn(Optional.of(new WithdrawalRepository.StateRow("wd_3", "user_99", "life_xyz", "FAILED", "DELETE_VERIFICATION_FAILED")))
                .thenReturn(Optional.of(new WithdrawalRepository.StateRow("wd_3", "user_99", "life_xyz", "FAILED", "DELETE_VERIFICATION_FAILED")));
        when(withdrawal.deleteAllUserData("user_99"))
                .thenReturn(new WithdrawalRepository.DeleteCounts(1, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
        when(withdrawal.countRemainingUserData("user_99")).thenReturn(0);
        when(withdrawal.markDone(eq("wd_3"), any(OffsetDateTime.class))).thenReturn(true);

        handler.handle("evt_wd_3_retry", event);

        verify(withdrawal, never()).insertBlocked(any(), any(), any(), any());
        verify(withdrawal).touch("wd_3");
        verify(withdrawal).markDone(eq("wd_3"), any(OffsetDateTime.class));
        verify(outbox).withdrawalProcessed(eq("wd_3"), eq(2L), eq("DONE"), isNull(), any(OffsetDateTime.class));
    }
}

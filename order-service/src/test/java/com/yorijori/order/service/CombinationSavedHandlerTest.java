package com.yorijori.order.service;

import com.yorijori.order.dto.CombinationSavedEvent;
import com.yorijori.order.repository.InboxRepository;
import com.yorijori.order.repository.SavedCombinationRepository;
import com.yorijori.order.repository.WithdrawalRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** EVT-005 (팀 명세): 순서가 바뀐 SAVE·UNSAVE, 7일 만료 정리(개수 제한 없음), 탈퇴 뒤 도착한 이벤트. */
class CombinationSavedHandlerTest {

    private static final String USER = "user_1";
    private static final String COMBO = "c1";
    private static final String ROW = "sc1";

    private SavedCombinationRepository saved;
    private InboxRepository inbox;
    private WithdrawalRepository withdrawal;
    private CombinationSavedHandler handler;

    @BeforeEach
    void setUp() {
        saved = mock(SavedCombinationRepository.class);
        inbox = mock(InboxRepository.class);
        withdrawal = mock(WithdrawalRepository.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        handler = new CombinationSavedHandler(saved, inbox, withdrawal, tx);
        when(inbox.markProcessed(anyString(), anyString(), anyString(), anyString(), anyLong())).thenReturn(true);
    }

    private static CombinationSavedEvent event(String id, String action, long version, boolean withItems) {
        List<CombinationSavedEvent.Item> items = withItems
                ? List.of(new CombinationSavedEvent.Item("p1", "p1", 1, "MAIN")) : null;
        return new CombinationSavedEvent(id, USER, COMBO, action, version, "camping", "COOK", 2, "캠핑", null,
                items, "2026-12-22T01:00:00Z");
    }

    private void existingRow(long sourceVersion) {
        when(saved.findBySourceIncludingDeleted(USER, COMBO)).thenReturn(Optional.of(
                new SavedCombinationRepository.SavedRow(ROW, USER, COMBO, "캠핑", null, false)));
        when(saved.sourceVersion(ROW)).thenReturn(sourceVersion);
    }

    @Test
    void 편집보다_늦게_온_SAVE도_저장_여부는_반영하고_구성은_무시한다() {
        existingRow(7); // DRAFT v7이 먼저 반영됨

        handler.handle(event("e-save", "SAVE", 5, true)); // SAVE v5가 늦게 도착

        verify(saved).setSaved(List.of(ROW), true);
        verify(saved, never()).replaceComposition(anyString(), anyString(), anyString(), anyString(), anyInt(), any(),
                anyLong());
    }

    @Test
    void 같은_상황의_다른_조합을_SAVE해도_그_조합만_저장하고_다른_조합은_건드리지_않는다() {
        // 12/24 팀 결정 C안: camping 조합이 이미 저장돼 있어도 새 camping 조합(c1)은 따로 저장된다
        handler.handle(event("e-save-new", "SAVE", 1, true));

        verify(saved).insertFromEvent(anyString(), eq(USER), eq(COMBO), eq("camping"), eq("캠핑"), eq("COOK"),
                eq(2), any(), eq(1L), eq(true), any(OffsetDateTime.class));
        verify(saved, never()).setSaved(any(), anyBoolean());   // 다른 조합을 임시 저장으로 보내지 않음
        verify(saved, never()).markDeleted(any());              // 다른 조합을 지우지 않음
    }

    @Test
    void UNSAVE는_임시_저장으로_돌리지_않고_삭제한다() {
        existingRow(9);

        handler.handle(event("e-unsave", "UNSAVE", 8, false)); // 늦게 와도 반영

        verify(saved).markDeleted(List.of(ROW));
        verify(saved, never()).setSaved(any(), anyBoolean());
    }

    @Test
    void 새_version의_DRAFT는_구성만_바꾸고_저장_여부는_그대로() {
        existingRow(3);

        handler.handle(event("e-draft", "DRAFT", 4, true));

        verify(saved).replaceComposition(eq(ROW), eq("camping"), eq("캠핑"), eq("COOK"), eq(2), any(), eq(4L));
        verify(saved, never()).setSaved(any(), anyBoolean());
    }

    @Test
    void 임시_저장은_개수가_많아도_이벤트_때_지우지_않는다() {
        existingRow(1);

        handler.handle(event("e-draft2", "DRAFT", 2, true));

        verify(saved, never()).markDraftsDeleted(any());
    }

    @Test
    void 한_시간마다_7일_지난_임시_저장만_삭제_상태로() {
        when(saved.findUsersWithExpiredDrafts(any(OffsetDateTime.class))).thenReturn(List.of(USER));
        when(saved.findExpiredDrafts(eq(USER), any(OffsetDateTime.class))).thenReturn(List.of("old1"));
        when(saved.markDraftsDeleted(List.of("old1"))).thenReturn(1);

        handler.removeExpiredDrafts();

        verify(saved).lockUser(USER);
        verify(saved).markDraftsDeleted(List.of("old1"));
    }

    @Test
    void 탈퇴_뒤에_온_이벤트는_반영하지_않는다() {
        when(withdrawal.isWithdrawn(USER)).thenReturn(true);

        handler.handle(event("e-late", "SAVE", 1, true));

        verify(saved, never()).insertFromEvent(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyInt(), any(), anyLong(), anyBoolean(), any());
        verify(saved, never()).setSaved(any(), anyBoolean());
        verify(saved, never()).markDraftsDeleted(any());
    }

    @Test
    void 이미_처리한_eventId는_무시한다() {
        when(inbox.markProcessed(anyString(), eq("e-dup"), anyString(), anyString(), anyLong())).thenReturn(false);

        handler.handle(event("e-dup", "SAVE", 1, true));

        verify(saved, never()).findBySourceIncludingDeleted(anyString(), anyString());
    }
}

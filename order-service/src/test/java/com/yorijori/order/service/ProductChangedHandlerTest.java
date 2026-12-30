package com.yorijori.order.service;

import com.yorijori.order.domain.InvalidEventException;
import com.yorijori.order.dto.ProductChangedEvent;
import com.yorijori.order.repository.InboxRepository;
import com.yorijori.order.repository.ProductSnapshotRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProductChangedHandlerTest {

    private ProductSnapshotRepository snapshots;
    private InboxRepository inbox;
    private ProductChangedHandler handler;

    @BeforeEach
    void setUp() {
        snapshots = mock(ProductSnapshotRepository.class);
        inbox = mock(InboxRepository.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        handler = new ProductChangedHandler(snapshots, inbox, tx, new ObjectMapper());
    }

    @Test
    void appliesCreatedUpdatedAndDeletedProducts() {
        ProductChangedEvent.Product updated = new ProductChangedEvent.Product(
                "5027861", "UPDATED", 5L, "한우 불고기", "태우한우", "정육", "cat_1", "한우",
                "https://img/1.jpg", "https://url/1", "200g",
                new BigDecimal("20000"), new BigDecimal("18000"),
                false, true, "COOK", "sem_beef",
                List.of(new ProductChangedEvent.AllergenLabel("BEEF", "CONTAINS", "VERIFIED")),
                120L, new BigDecimal("4.80"), List.of("attr_1"));
        ProductChangedEvent.Product deleted = new ProductChangedEvent.Product(
                "5000069", "DELETED", 6L, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null);
        ProductChangedEvent event = new ProductChangedEvent(
                "evt_p_1", "batch_1", "cat-v2", List.of(updated, deleted), "2026-12-19T14:00:00+09:00");

        when(inbox.markProcessed(ProductChangedHandler.CONSUMER, "evt_p_1", "catalog-service", "batch_1", 6L))
                .thenReturn(true);
        when(snapshots.applyCatalogChange(eq(updated), eq("cat-v2"), anyString(), anyString())).thenReturn(true);
        when(snapshots.markDeleted(eq(deleted), eq("cat-v2"), any(OffsetDateTime.class), anyString())).thenReturn(true);

        handler.handle(event);

        verify(snapshots).applyCatalogChange(eq(updated), eq("cat-v2"), anyString(), anyString());
        verify(snapshots).markDeleted(eq(deleted), eq("cat-v2"), eq(OffsetDateTime.parse("2026-12-19T14:00:00+09:00")),
                anyString());
    }

    @Test
    void ignoresDuplicateEventId() {
        ProductChangedEvent.Product p = new ProductChangedEvent.Product(
                "5027861", "CREATED", 1L, "한우 불고기", null, null, null, null,
                null, null, null, new BigDecimal("19960"), null,
                false, true, null, null, null, null, null, null);
        ProductChangedEvent event = new ProductChangedEvent(
                "evt_dup", "batch_1", "cat-v1", List.of(p), "2026-12-19T14:00:00+09:00");

        when(inbox.markProcessed(anyString(), eq("evt_dup"), anyString(), anyString(), anyLong())).thenReturn(false);

        handler.handle(event);

        verify(snapshots, never()).applyCatalogChange(any(), any(), any(), any());
        verify(snapshots, never()).markDeleted(any(), any(), any(), any());
    }

    @Test
    void rejectsInvalidChangeType() {
        ProductChangedEvent.Product bad = new ProductChangedEvent.Product(
                "5027861", "INVALID", 1L, "한우", null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null);
        ProductChangedEvent event = new ProductChangedEvent(
                "evt_bad", "batch_1", "cat-v1", List.of(bad), "2026-12-19T14:00:00+09:00");

        assertThatThrownBy(() -> handler.handle(event))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("changeType");
    }

    @Test
    void 상품_ID_오름차순으로_반영하고_같은_상품은_이벤트_순서를_지킨다() {
        // 장바구니 조회(ProductLookup)와 같은 순서로 잠가야 서로 교착이 나지 않는다
        ProductChangedEvent.Product later1 = updatedProduct("5059807", 1L);
        ProductChangedEvent.Product first = new ProductChangedEvent.Product(
                "5059790", "DELETED", 2L, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null);
        ProductChangedEvent.Product later2 = updatedProduct("5059807", 3L);
        ProductChangedEvent event = new ProductChangedEvent(
                "evt_order", "batch_1", "cat-v2", List.of(later1, first, later2), "2026-12-19T14:00:00+09:00");
        when(inbox.markProcessed(anyString(), eq("evt_order"), anyString(), anyString(), anyLong())).thenReturn(true);

        handler.handle(event);

        InOrder order = inOrder(snapshots);
        order.verify(snapshots).markDeleted(eq(first), any(), any(), any());
        order.verify(snapshots).applyCatalogChange(eq(later1), any(), any(), any());
        order.verify(snapshots).applyCatalogChange(eq(later2), any(), any(), any());
    }

    private static ProductChangedEvent.Product updatedProduct(String id, long revision) {
        return new ProductChangedEvent.Product(
                id, "UPDATED", revision, "상품 " + id, null, null, null, null,
                null, null, null, new BigDecimal("1000"), null,
                false, true, null, null, null, null, null, null);
    }
}

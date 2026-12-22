package com.yorijori.order.service;

import com.yorijori.order.config.OutboxProperties;
import com.yorijori.order.repository.OutboxRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxPublisherTest {

    private OutboxRepository outbox;
    private StreamOperations<String, String, String> streamOps;
    private OutboxProperties props;
    private OutboxPublisher publisher;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        outbox = mock(OutboxRepository.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        streamOps = mock(StreamOperations.class);
        when(redis.<String, String>opsForStream()).thenReturn(streamOps);

        props = new OutboxProperties();
        props.setBatchSize(50);
        props.setMaxAttempts(10);
        props.setStreams(Map.of(OutboxRepository.ORDER_PAID, "order-events"));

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

        publisher = new OutboxPublisher(outbox, redis, props, tx);
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishesOrderPaidWithCommonEnvelopeAndMarksPublished() {
        OffsetDateTime occurredAt = OffsetDateTime.of(2026, 12, 19, 13, 50, 0, 0, ZoneOffset.ofHours(9));
        String payload = "{\"orderId\":\"ord_1\",\"userId\":\"42\",\"orderedAt\":\"2026-12-19T13:50:00+09:00\",\"purchaseCombinationIds\":[\"pc_1\"]}";
        OutboxRepository.OutboxRow row = new OutboxRepository.OutboxRow(
                "evt_1", "OrderPaid", "purchase_order", "ord_1", 2L, "evt-002.v1", payload, occurredAt, 0);

        when(outbox.findPendingIds(props.getStreams().keySet(), 10, 50)).thenReturn(List.of("evt_1"));
        when(outbox.lockPending("evt_1")).thenReturn(Optional.of(row));
        when(streamOps.add(eq("order-events"), any(Map.class), any(XAddOptions.class)))
                .thenReturn(RecordId.of("1700000000000-0"));

        int count = publisher.publishPending();

        assertThat(count).isEqualTo(1);
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<XAddOptions> options = ArgumentCaptor.forClass(XAddOptions.class);
        verify(streamOps).add(eq("order-events"), captor.capture(), options.capture());
        // 길이 제한: MAXLEN ~ 100000 (설정 기본값)
        assertThat(options.getValue().getMaxlen()).isEqualTo(100_000L);
        assertThat(options.getValue().isApproximateTrimming()).isTrue();
        assertThat(captor.getValue())
                .containsEntry("eventId", "evt_1")
                .containsEntry("eventType", "OrderPaid")
                .containsEntry("aggregateType", "purchase_order")
                .containsEntry("aggregateId", "ord_1")
                .containsEntry("aggregateRevision", "2")
                .containsEntry("schemaVersion", "evt-002.v1")
                .containsEntry("occurredAt", "2026-12-19T04:50:00Z") // 공통 규격: UTC
                .containsEntry("payload", payload);
        verify(outbox).markPublished("evt_1");
        verify(outbox, never()).recordAttempt(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void stopsBatchWithoutBurningAttemptsWhenRedisIsDown() {
        OffsetDateTime occurredAt = OffsetDateTime.of(2026, 12, 19, 13, 50, 0, 0, ZoneOffset.ofHours(9));
        OutboxRepository.OutboxRow row1 = new OutboxRepository.OutboxRow(
                "evt_1", "OrderPaid", "purchase_order", "ord_1", 2L, "evt-002.v1", "{}", occurredAt, 0);

        when(outbox.findPendingIds(any(), anyInt(), anyInt())).thenReturn(List.of("evt_1", "evt_2"));
        when(outbox.lockPending("evt_1")).thenReturn(Optional.of(row1));
        when(streamOps.add(eq("order-events"), any(Map.class), any(XAddOptions.class)))
                .thenThrow(new RedisConnectionFailureException("connection refused"));

        int count = publisher.publishPending();

        assertThat(count).isEqualTo(0);
        verify(outbox, never()).markPublished(any());
        verify(outbox, never()).recordAttempt(any());
        verify(outbox, never()).lockPending("evt_2");
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordsAttemptAndContinuesOnUnexpectedError() {
        OffsetDateTime occurredAt = OffsetDateTime.of(2026, 12, 19, 13, 50, 0, 0, ZoneOffset.ofHours(9));
        OutboxRepository.OutboxRow row1 = new OutboxRepository.OutboxRow(
                "evt_1", "OrderPaid", "purchase_order", "ord_1", 2L, "evt-002.v1", "{}", occurredAt, 0);
        OutboxRepository.OutboxRow row2 = new OutboxRepository.OutboxRow(
                "evt_2", "OrderPaid", "purchase_order", "ord_2", 2L, "evt-002.v1", "{}", occurredAt, 0);

        when(outbox.findPendingIds(any(), anyInt(), anyInt())).thenReturn(List.of("evt_1", "evt_2"));
        when(outbox.lockPending("evt_1")).thenReturn(Optional.of(row1));
        when(outbox.lockPending("evt_2")).thenReturn(Optional.of(row2));
        when(streamOps.add(eq("order-events"), any(Map.class), any(XAddOptions.class)))
                .thenThrow(new IllegalStateException("bad payload"))
                .thenReturn(RecordId.of("1700000000001-0"));

        int count = publisher.publishPending();

        assertThat(count).isEqualTo(1);
        verify(outbox).recordAttempt("evt_1");
        verify(outbox).markPublished("evt_2");
    }

    @Test
    void maxLenZeroDisablesTrimming() {
        assertThat(OutboxPublisher.addOptions(0).hasMaxlen()).isFalse();
        assertThat(OutboxPublisher.addOptions(5_000).getMaxlen()).isEqualTo(5_000L);
    }
}

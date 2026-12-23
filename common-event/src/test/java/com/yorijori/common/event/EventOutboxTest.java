package com.yorijori.common.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class EventOutboxTest extends EventTestSupport {

    @Test
    void 업무_데이터와_같은_트랜잭션에서만_남긴다() {
        assertThatThrownBy(() -> service.outbox.append("A", "sample", "a1", 1, "v1", OffsetDateTime.now(), Map.of()))
                .isInstanceOf(IllegalStateException.class);

        service.tx.executeWithoutResult(status -> {
            service.outbox.append("A", "sample", "a1", 1, "v1", OffsetDateTime.now(), Map.of());
            status.setRollbackOnly();
        });
        assertThat(service.jdbc.sql("SELECT COUNT(*) FROM outbox_event").query(Long.class).single()).isZero();
    }

    @Test
    void 공통_봉투로_순서대로_발행하고_등록하지_않은_이벤트는_남겨_둔다() {
        String second = service.append("A", 2);
        String first = service.append("A", 1);
        String internal = service.append("Internal", 3);

        assertThat(service.publisher(props(Map.of("A", stream))).publishPending()).isEqualTo(2);

        var messages = service.messages(stream);
        assertThat(messages).extracting(m -> m.getValue().get("eventId")).containsExactly(first, second);
        assertThat(messages.get(0).getValue()).containsOnly(
                Map.entry("eventId", first), Map.entry("eventType", "A"), Map.entry("aggregateType", "sample"),
                Map.entry("aggregateId", "a1"), Map.entry("aggregateRevision", "1"),
                Map.entry("schemaVersion", "sample.v1"), Map.entry("occurredAt", "2026-12-22T00:00:01Z"),
                Map.entry("payload", "{\"n\": 1}"));
        assertThat(service.outboxRow(first).get("published_at")).isNotNull();
        assertThat(service.outboxRow(first)).containsEntry("attempt_count", 1);
        assertThat(service.outboxRow(internal).get("published_at")).isNull();
    }

    @Test
    void 길이_제한은_스트림별_값이_있으면_그_값을_쓴다() {
        String small = name + "-small";
        EventProperties props = props(Map.of("A", stream, "B", small), Map.of(small, 100L));
        IntStream.rangeClosed(1, 300).forEach(i -> {
            service.append("A", i);
            service.append("B", i);
        });
        EventOutboxPublisher publisher = service.publisher(props);
        while (publisher.publishPending() > 0) { }

        assertThat(service.messages(stream)).hasSize(300);
        assertThat(service.messages(small).size()).isBetween(100, 199);
    }

    @Test
    void 재발행은_같은_eventId로_다시_보내고_시도_횟수를_0부터_센다() {
        String e1 = service.append("A", 1);
        String e2 = service.append("A", 2);
        EventOutboxPublisher publisher = service.publisher(props(Map.of("A", stream)));
        assertThat(service.outbox.requeue(List.of(e1))).isZero(); // 아직 발행 전이면 곧 나간다
        publisher.publishPending();

        assertThat(service.outbox.requeue(List.of(e1))).isEqualTo(1);
        assertThat(service.outboxRow(e1)).containsEntry("attempt_count", 0).containsEntry("published_at", null);
        publisher.publishPending();
        assertThat(service.outboxRow(e1)).containsEntry("attempt_count", 1);

        assertThat(service.outbox.requeueLatest("A", "a1")).isEqualTo(1); // revision이 가장 큰 e2
        publisher.publishPending();

        assertThat(service.messages(stream)).extracting(m -> m.getValue().get("eventId"))
                .containsExactly(e1, e2, e1, e2);
    }

    @Test
    void 구간_재발행을_0이_나올_때까지_되풀이해도_한_번씩만_다시_보낸다() {
        IntStream.rangeClosed(1, 10).forEach(i -> service.append("A", i));
        EventOutboxPublisher publisher = service.publisher(props(Map.of("A", stream)));
        publisher.publishPending();
        OffsetDateTime last = service.jdbc.sql("SELECT MAX(published_at) FROM outbox_event")
                .query(OffsetDateTime.class).single();

        // 끝이 미래면 방금 다시 보낸 이벤트가 또 걸리므로 막는다
        assertThatThrownBy(() -> service.outbox.requeuePublishedBetween("A", last.minusHours(1), last.plusMinutes(1), 4))
                .isInstanceOf(IllegalArgumentException.class);

        int total = 0;
        for (int n; (n = service.outbox.requeuePublishedBetween("A", last.minusHours(1), last, 4)) > 0; total += n) {
            publisher.publishPending();
        }
        assertThat(total).isEqualTo(10);
        assertThat(service.messages(stream)).hasSize(20);
    }

    @Test
    void 이벤트_자체_문제면_정한_횟수_뒤에_멈추고_다른_이벤트는_보낸다() {
        String broken = service.append("A", 1);
        String ok = service.append("A", 2);
        service.jdbc.sql("UPDATE outbox_event SET payload = '[\"가짜닉네임\"]' WHERE event_id = ?").param(broken).update();
        EventOutboxPublisher publisher = service.publisher(props(Map.of("A", stream)));

        IntStream.range(0, 5).forEach(i -> publisher.publishPending());

        assertThat(service.outboxRow(broken)).containsEntry("attempt_count", 3).containsEntry("published_at", null);
        assertThat(logs("ERROR")).singleElement().asString().contains(broken);
        assertThat(allLogs()).doesNotContain("가짜닉네임");
        assertThat(service.messages(stream)).extracting(m -> m.getValue().get("eventId")).containsExactly(ok);

        // 고친 뒤 재발행하면 나간다
        service.jdbc.sql("UPDATE outbox_event SET payload = '{}' WHERE event_id = ?").param(broken).update();
        assertThat(service.outbox.requeue(List.of(broken))).isEqualTo(1);
        assertThat(publisher.publishPending()).isEqualTo(1);
    }

    @Test
    void 태스크_둘이_함께_발행해도_한_번씩만_보낸다() {
        IntStream.rangeClosed(1, 300).forEach(i -> service.append("A", i));

        service.start(props(Map.of("A", stream)));
        service.start(props(Map.of("A", stream)));
        await("발행", () -> service.jdbc.sql("SELECT COUNT(*) FROM outbox_event WHERE published_at IS NULL")
                .query(Long.class).single() == 0);

        assertThat(service.messages(stream)).extracting(m -> m.getValue().get("eventId")).hasSize(300)
                .doesNotHaveDuplicates();
    }

    @Test
    void 다른_서비스의_스키마는_건드리지_않는다() {
        Service other = new Service(name + "x");
        String mine = service.append("A", 1);
        String others = other.append("A", 2);

        service.publisher(props(Map.of("A", stream))).publishPending();

        assertThat(service.outbox.requeue(List.of(mine, others))).isEqualTo(1);
        assertThat(service.messages(stream)).hasSize(1);
        assertThat(other.outboxRow(others)).containsEntry("attempt_count", 0).containsEntry("published_at", null);
        // 계정 권한으로도 막혀 있는 상태에서 위 동작이 모두 됐다
        assertThatThrownBy(() -> service.jdbc.sql("SELECT 1 FROM " + name + "x.outbox_event").query().listOfRows())
                .rootCause().hasMessageContaining("permission denied");
    }
}

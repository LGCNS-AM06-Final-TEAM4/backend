package com.yorijori.common.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class EventSubscriberTest extends EventTestSupport {

    @Test
    void 한_스트림에_여러_이벤트가_와도_각자의_handler로_가고_무시하기로_한_것은_건너뛴다() {
        service.send("A", "a1", 1);
        service.send("Ignored", "x1", 2);
        service.send("B", "b1", 3);

        service.start(props(Set.of("Ignored"), Duration.ofMinutes(30)), service.recording("A"), service.recording("B"));

        await("처리", () -> service.appliedRevisions().size() == 2 && service.pending() == 0);
        assertThat(service.appliedRevisions()).containsExactly(1L, 3L);
        assertThat(service.jdbc.sql("SELECT consumer_name FROM inbox_event ORDER BY 1").query(String.class).list())
                .containsExactly("consumer.A", "consumer.B");
        assertThat(service.redis.hasKey(dead)).isFalse();
        assertThat(logs("WARN")).isEmpty();
    }

    @Test
    void 처리_중에_멈추면_ACK하지_않고_새_태스크가_바로_이어받는다() {
        AtomicBoolean entered = new AtomicBoolean();
        IntStream.rangeClosed(1, 5).forEach(i -> service.send("A", "e" + i, i));
        EventWorkers first = service.start(props(Map.of()),
                EventSubscription.of(stream, "A", "consumer.A", "test", event -> {
                    service.apply(event);
                    entered.set(true);
                    sleep(60_000);
                }));
        await("처리 시작", entered::get);
        first.stop();

        assertThat(service.appliedRevisions()).isEmpty(); // 업무 데이터도 inbox도 롤백
        assertThat(service.pending()).isEqualTo(5);

        long started = System.nanoTime();
        service.start(props(Map.of()), service.recording("A"));
        await("이어받기", () -> service.appliedRevisions().size() == 5 && service.pending() == 0);

        assertThat(service.appliedRevisions()).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(10_000);
        assertThat(service.streams.groups(stream).get(0).consumerCount()).isEqualTo(1); // 옛 consumer가 남지 않는다
    }

    @Test
    void 같은_eventId가_다시_와도_한_번만_반영한다() {
        service.send("A", "same", 1);
        service.send("A", "same", 1);
        service.send("A", "next", 2);

        service.start(props(Map.of()), service.recording("A"));

        await("처리", () -> service.appliedRevisions().contains(2L) && service.pending() == 0);
        assertThat(service.appliedRevisions()).containsExactly(1L, 2L);
    }

    @Test
    void 태스크_둘이_함께_떠_있다가_하나가_멈춰도_빠짐과_중복이_없다() {
        AtomicInteger calls = new AtomicInteger();
        EventSubscription slow = EventSubscription.of(stream, "A", "consumer.A", "test", event -> {
            calls.incrementAndGet();
            service.apply(event);
            sleep(3);
        });
        EventWorkers old = service.start(props(Map.of()), slow);
        service.start(props(Map.of()), slow);
        for (int i = 1; i <= 300; i++) {
            service.send("A", "e" + i, i);
        }
        await("절반 처리", () -> service.appliedRevisions().size() > 100);
        old.stop();

        await("전부 처리", () -> service.appliedRevisions().size() >= 300 && service.pending() == 0);
        assertThat(service.appliedRevisions()).containsExactlyInAnyOrderElementsOf(
                LongStream.rangeClosed(1, 300).boxed().toList());
        assertThat(service.redis.hasKey(dead)).isFalse();
        assertThat(calls.get()).isGreaterThanOrEqualTo(300);
    }

    @Test
    void 고칠_수_없는_이벤트는_바로_그_밖의_실패는_정한_횟수_뒤에_격리하고_다음으로_넘어간다() {
        AtomicInteger calls = new AtomicInteger();
        Map<String, String> noId = fields("A", "x", 1);
        noId.remove("eventId");
        service.streams.add(stream, noId);
        service.send("A", "bug", 2);
        service.send("A", "ok", 3);

        service.start(props(Map.of()), EventSubscription.of(stream, "A", "consumer.A", "test", event -> {
            service.apply(event);
            if (event.eventId().equals("bug")) {
                calls.incrementAndGet();
                throw new IllegalStateException("secret-value");
            }
        }));

        await("처리", () -> service.appliedRevisions().contains(3L) && service.pending() == 0);
        assertThat(calls.get()).isEqualTo(3); // maxAttempts
        assertThat(service.appliedRevisions()).containsExactly(3L); // 실패한 처리는 롤백
        assertThat(service.messages(dead)).hasSize(2);
        assertThat(service.messages(dead).get(0).getValue().get("error")).contains("eventId 없음");
        assertThat(service.messages(dead).get(1).getValue()).containsEntry("eventId", "bug")
                .containsKeys("originalId", "payload");
        assertThat(String.join("\n", logs("ERROR"))).contains("bug").doesNotContain("secret-value");
        // inbox에 남지 않았으므로 원인을 고치고 다시 보내면 처리된다
        assertThat(service.jdbc.sql("SELECT event_id FROM inbox_event").query(String.class).list())
                .containsExactly("ok");
    }

    @Test
    void 예외_메시지에_든_값은_error와_로그에_남지_않고_예외_종류만_남는다() {
        List.of("DB", "JSON", "BUG", "WRAPPED").forEach(kind -> service.send("A", kind, 1));

        service.start(props(Map.of()), EventSubscription.of(stream, "A", "consumer.A", "test", event -> {
            switch (event.eventId()) {
                // PostgreSQL은 "Failing row contains (...)"로 행 전체를, Jackson은 읽지 못한 글자를 메시지에 넣는다
                case "DB" -> service.jdbc.sql("INSERT INTO applied (event_id, revision) VALUES ('가짜닉네임', NULL)")
                        .update();
                case "JSON" -> new JsonMapper().readTree("{\"name\": 가짜닉네임}");
                case "BUG" -> throw new IllegalStateException("가짜닉네임");
                default -> throw new IllegalStateException("가짜닉네임", new IllegalArgumentException("가짜닉네임"));
            }
        }));

        await("격리", () -> Long.valueOf(4).equals(service.streams.size(dead)) && service.pending() == 0);
        List<String> errors = service.messages(dead).stream().map(m -> m.getValue().get("error")).toList();
        assertThat(errors).noneMatch(error -> error.contains("가짜닉네임"));
        assertThat(errors.get(0)).contains("DataIntegrityViolationException", "PSQLException");
        assertThat(errors.get(1)).contains("StreamReadException");
        assertThat(errors.get(2)).contains("IllegalStateException");
        assertThat(errors.get(3)).contains("IllegalStateException", "IllegalArgumentException");
        assertThat(logs("WARN")).isNotEmpty(); // 격리하기 전 재시도 로그도 함께 확인한다
        assertThat(allLogs()).contains("PSQLException", "StreamReadException").doesNotContain("가짜닉네임");
    }

    @Test
    void 직접_트랜잭션을_나누는_handler도_마지막에_inbox로_중복을_막는다() {
        EventSubscription twoStep = EventSubscription.selfManaged(stream, "A", "consumer.A", "test", event -> {
            service.tx.executeWithoutResult(status ->
                    service.jdbc.sql("CREATE TABLE IF NOT EXISTS blocked (id INT)").update()); // 먼저 커밋
            service.tx.executeWithoutResult(status -> {
                if (service.inbox.markProcessed("consumer.A", "test", event)) {
                    service.apply(event);
                }
            });
        });
        service.send("A", "same", 7);
        service.send("A", "same", 7);

        service.start(props(Map.of()), twoStep);

        await("처리", () -> !service.appliedRevisions().isEmpty() && service.pending() == 0
                && service.streams.groups(stream).get(0).lastDeliveredId()
                        .equals(service.streams.info(stream).lastGeneratedId()));
        assertThat(service.appliedRevisions()).containsExactly(7L);
        assertThat(service.inbox.maxRevision("consumer.A", "a1", "other")).isEqualTo(7);
        assertThat(service.inbox.maxRevision("consumer.A", "a1", "same")).isEqualTo(-1);
    }

    @Test
    void 길이_제한으로_잘린_이벤트를_로그로_남기고_재발행하면_빠진_것만_채운다() {
        EventProperties props = props(Map.of("A", stream), Map.of(stream, 100L));
        EventOutboxPublisher publisher = service.publisher(props);
        IntStream.rangeClosed(1, 5).forEach(i -> service.append("A", i));
        publisher.publishPending();

        // 5건을 받아 놓고 처리하지 못한 채 멈춘다
        AtomicBoolean entered = new AtomicBoolean();
        EventWorkers stuck = service.start(props(Map.of()),
                EventSubscription.of(stream, "A", "consumer.A", "test", event -> {
                    entered.set(true);
                    sleep(60_000);
                }));
        await("받기", entered::get);
        stuck.stop();
        // 멈춘 동안 595건이 더 쌓여 앞부분이 잘린다
        IntStream.rangeClosed(6, 600).forEach(i -> service.append("A", i));
        while (publisher.publishPending() > 0) { }
        int left = service.messages(stream).size();
        assertThat(left).isBetween(100, 299); // "~"라 100개 단위로 조금 더 남는다

        service.start(props(Map.of()), service.recording("A"));
        await("남은 것 처리", () -> service.appliedRevisions().size() == left && service.pending() == 0);

        List<String> warnings = logs("WARN");
        assertThat(warnings).filteredOn(m -> m.startsWith("ACK 전에")).hasSize(5).allMatch(m -> m.contains("streamId="));
        assertThat(warnings).filteredOn(m -> m.startsWith("읽기 전에")).singleElement().asString()
                .contains((600 - 5 - left) + "건");

        // 발행 서비스: 길이 제한보다 작은 묶음으로 나눠 재발행
        OffsetDateTime to = service.jdbc.sql("SELECT MAX(published_at) FROM outbox_event").query(OffsetDateTime.class)
                .single();
        OffsetDateTime from = to.minusHours(1);
        int total = 0;
        for (int n; (n = service.outbox.requeuePublishedBetween("A", from, to, 50)) > 0; total += n) {
            while (publisher.publishPending() > 0) { }
            await("묶음 처리", () -> service.pending() == 0 && service.streams.groups(stream).get(0).lastDeliveredId()
                    .equals(service.streams.info(stream).lastGeneratedId()));
        }

        assertThat(total).isEqualTo(600);
        assertThat(service.appliedRevisions()).containsExactlyInAnyOrderElementsOf(
                LongStream.rangeClosed(1, 600).boxed().toList());
        assertThat(logs("WARN")).hasSameSizeAs(warnings); // 재발행 중에는 더 잘리지 않았다
    }

    @Test
    void 다_읽은_뒤에_잘린_것은_유실로_보지_않는다() {
        EventProperties props = props(Map.of("A", stream), Map.of(stream, 100L));
        service.start(props(Map.of()), service.recording("A"));
        EventOutboxPublisher publisher = service.publisher(props);
        for (int batch = 0; batch < 8; batch++) {
            int base = batch * 50;
            IntStream.rangeClosed(1, 50).forEach(i -> service.append("A", base + i));
            publisher.publishPending();
            await("묶음 처리", () -> service.appliedRevisions().size() == base + 50);
        }

        assertThat(service.messages(stream).size()).isLessThan(400);
        assertThat(logs("WARN")).isEmpty();
    }
}

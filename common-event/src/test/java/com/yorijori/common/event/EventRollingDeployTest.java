package com.yorijori.common.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 배포 중 옛 태스크와 새 태스크가 함께 떠 있을 때 이벤트가 사라지거나 옛 값으로 덮이지 않는지 본다. */
class EventRollingDeployTest extends EventTestSupport {

    private static final Duration LONG_HOLD = Duration.ofMinutes(30);

    @Test
    void 옛_태스크가_모르는_이벤트는_새_태스크가_이어받고_그동안_다른_이벤트는_막히지_않는다() {
        EventWorkers old = service.start(props(Map.of()), service.recording("A"));
        IntStream.rangeClosed(1, 50).forEach(i -> { // 한 번에 읽는 10건을 넘겨, 모르는 이벤트만 가득한 묶음도 만든다
            service.send("New", "n" + i, 1000 + i);
            service.send("New", "m" + i, 2000 + i);
            service.send("A", "a" + i, i);
        });
        await("옛 태스크가 아는 것 처리", () -> service.appliedRevisions().size() == 50 && service.pending() == 100);
        assertThat(service.appliedRevisions()).isEqualTo(LongStream.rangeClosed(1, 50).boxed().toList());

        service.start(props(Map.of()), service.recording("A"), service.recording("New"));
        IntStream.rangeClosed(51, 100).forEach(i -> {
            service.send("New", "n" + i, 1000 + i);
            service.send("A", "a" + i, i);
        });
        await("둘이 함께 처리", () -> service.appliedRevisions().size() >= 250 && service.pending() == 0);
        old.stop();

        assertThat(service.appliedRevisions()).containsExactlyInAnyOrderElementsOf(LongStream.concat(
                LongStream.rangeClosed(1, 100),
                LongStream.concat(LongStream.rangeClosed(1001, 1100), LongStream.rangeClosed(2001, 2050)))
                .boxed().toList());
        assertThat(service.redis.hasKey(dead)).isFalse();
        assertThat(logs("WARN")).singleElement().asString().contains("New"); // 종류마다 한 번
    }

    @Test
    void 옛_태스크가_내려간_뒤에_뜬_새_태스크도_이어받는다() {
        EventWorkers old = service.start(props(Map.of()), service.recording("A"));
        service.send("New", "n1", 1);
        service.send("A", "a1", 2);
        await("옛 태스크 처리", () -> service.appliedRevisions().equals(List.of(2L)));
        old.stop();

        service.start(props(Map.of()), service.recording("A"), service.recording("New"));

        await("이어받기", () -> service.pending() == 0);
        assertThat(service.appliedRevisions()).containsExactly(2L, 1L);
    }

    @Test
    void 끝내_받을_태스크가_없으면_정한_시간_뒤에_격리한다() {
        service.start(props(Set.of(), Duration.ofSeconds(3)), service.recording("A"));
        service.send("New", "n1", 1);
        service.send("A", "a1", 2);

        await("보류", () -> service.appliedRevisions().equals(List.of(2L)));
        assertThat(service.pending()).isEqualTo(1);
        assertThat(service.redis.hasKey(dead)).isFalse();

        await("격리", () -> service.pending() == 0);
        assertThat(service.messages(dead)).singleElement().satisfies(m -> assertThat(m.getValue())
                .containsEntry("eventId", "n1").containsKeys("originalId", "payload")
                .hasEntrySatisfying("error", error -> assertThat(error).contains("모르는 eventType")));
        assertThat(logs("ERROR")).singleElement().asString().contains("n1");
    }

    @Test
    void 모르는_이벤트를_두고_있어도_실패한_이벤트를_뒤_이벤트가_앞지르지_않는다() {
        AtomicInteger calls = new AtomicInteger();
        IntStream.rangeClosed(1, 25).forEach(i -> service.send("New", "n" + i, 100 + i));
        service.send("A", "retry", 1);
        IntStream.rangeClosed(2, 20).forEach(i -> service.send("A", "a" + i, i));

        service.start(props(Set.of(), LONG_HOLD), EventSubscription.of(stream, "A", "consumer.A", "test", event -> {
            if (event.eventId().equals("retry") && calls.incrementAndGet() < 3) {
                throw new IllegalStateException("두 번 실패한 뒤 성공");
            }
            service.apply(event);
        }));

        await("처리", () -> service.appliedRevisions().size() == 20 && service.pending() == 25);
        assertThat(service.appliedRevisions()).isEqualTo(LongStream.rangeClosed(1, 20).boxed().toList());
        assertThat(service.redis.hasKey(dead)).isFalse();
    }

    /**
     * 옛 이벤트(1)를 맡은 태스크가 maxRevision을 확인하고 아직 쓰지 않은 사이에, 다른 태스크가 새 이벤트(2)를 받는다.
     * 두 태스크가 pending을 다시 읽는 순간에 걸리면 겹치지 않으므로 대상을 바꿔 가며 되풀이한다.
     */
    @ParameterizedTest(name = "selfManaged={0}")
    @ValueSource(booleans = {false, true})
    void 태스크_둘이_같은_대상을_동시에_처리해도_옛_값이_새_값을_덮지_않는다(boolean selfManaged) {
        int rounds = 10;
        service.jdbc.sql("CREATE TABLE latest (aggregate_id VARCHAR(64) PRIMARY KEY, revision BIGINT NOT NULL)").update();
        Map<String, CountDownLatch> checked = new ConcurrentHashMap<>();
        IntStream.range(0, rounds).forEach(i -> checked.put("agg" + i, new CountDownLatch(1)));

        EventHandler reflect = event -> {
            boolean newest = event.aggregateRevision()
                    > service.inbox.maxRevision("consumer.A", event.aggregateId(), event.eventId());
            if (event.aggregateRevision() == 1) {
                checked.get(event.aggregateId()).countDown();
                sleep(400);
            }
            if (newest) {
                service.jdbc.sql("""
                        INSERT INTO latest VALUES (?, ?)
                        ON CONFLICT (aggregate_id) DO UPDATE SET revision = EXCLUDED.revision
                        """).params(event.aggregateId(), event.aggregateRevision()).update();
            }
        };
        EventSubscription subscription = selfManaged
                ? EventSubscription.selfManaged(stream, "A", "consumer.A", "test",
                        event -> service.tx.executeWithoutResult(status -> {
                            reflect.handle(event); // 확인을 기록보다 먼저 해도 안전해야 한다
                            service.inbox.markProcessed("consumer.A", "test", event);
                        }))
                : EventSubscription.of(stream, "A", "consumer.A", "test", reflect);
        service.start(props(Map.of()), subscription);
        service.start(props(Map.of()), subscription);

        for (int i = 0; i < rounds; i++) {
            String aggregateId = "agg" + i;
            sendTo(aggregateId, 1);
            assertThat(awaitLatch(checked.get(aggregateId))).isTrue();
            sendTo(aggregateId, 2);
            await("한 대상 처리", () -> inboxCount(aggregateId) == 2 && service.pending() == 0);
        }

        assertThat(service.jdbc.sql("SELECT aggregate_id FROM latest WHERE revision <> 2").query(String.class).list())
                .as("옛 값으로 덮인 대상").isEmpty();
        assertThat(service.redis.hasKey(dead)).isFalse();
    }

    private void sendTo(String aggregateId, long revision) {
        service.streams.add(stream, new EventEnvelope(aggregateId + "-" + revision, "A", "sample", aggregateId, revision,
                "sample.v1", OffsetDateTime.parse("2026-12-22T00:00:00Z"), "{}").toFields());
    }

    private int inboxCount(String aggregateId) {
        return service.jdbc.sql("SELECT COUNT(*) FROM inbox_event WHERE aggregate_id = ?").param(aggregateId)
                .query(Integer.class).single();
    }

    private static boolean awaitLatch(CountDownLatch latch) {
        try {
            return latch.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}

package com.yorijori.common.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

/** DB · Redis 컨테이너를 실제로 멈췄다 풀어 본다. */
class EventOutageTest extends EventTestSupport {

    private static final int EVENTS = 40;

    @Test
    void DB가_멈춰도_격리하지_않고_풀리면_순서대로_이어_처리한다() {
        service.start(props(Map.of()), service.recording("A"));
        service.send("A", "e1", 1);
        await("첫 처리", () -> service.appliedRevisions().size() == 1);

        whilePaused(POSTGRES, () -> {
            IntStream.rangeClosed(2, EVENTS).forEach(i -> service.send("A", "e" + i, i));
            sleep(7_000); // 시도 횟수 3번을 넘길 만큼
        });

        await("복구", () -> service.appliedRevisions().size() == EVENTS && service.pending() == 0);
        assertThat(service.appliedRevisions()).isEqualTo(LongStream.rangeClosed(1, EVENTS).boxed().toList());
        assertThat(service.redis.hasKey(dead)).isFalse();
        assertThat(logs("WARN")).isNotEmpty();
    }

    @Test
    void Redis가_멈춰도_outbox에_남아_있다가_풀리면_빠짐없이_한_번씩_반영한다() {
        service.start(props(Map.of("A", stream)), service.recording("A"));
        service.append("A", 1);
        await("첫 처리", () -> service.appliedRevisions().size() == 1);

        whilePaused(VALKEY, () -> {
            IntStream.rangeClosed(2, EVENTS).forEach(i -> service.append("A", i));
            sleep(7_000);
            assertThat(service.appliedRevisions()).containsExactly(1L);
        });

        await("복구", () -> service.appliedRevisions().size() >= EVENTS && service.pending() == 0);
        assertThat(service.appliedRevisions()).containsExactlyInAnyOrderElementsOf(
                LongStream.rangeClosed(1, EVENTS).boxed().toList());
        assertThat(service.jdbc.sql("SELECT MAX(attempt_count) FROM outbox_event").query(Integer.class).single())
                .isEqualTo(1); // 장애는 시도 횟수로 세지 않는다
        assertThat(service.redis.hasKey(dead)).isFalse();
    }

    @Test
    void Redis가_비워져도_그룹을_다시_만들어_이어_받는다() {
        service.start(props(Map.of()), service.recording("A"));
        service.send("A", "e1", 1);
        await("첫 처리", () -> service.appliedRevisions().size() == 1);

        service.redis.delete(stream);
        service.send("A", "e2", 2);

        await("이어 받기", () -> service.appliedRevisions().size() == 2);
        assertThat(service.appliedRevisions()).containsExactly(1L, 2L);
    }

    private static void whilePaused(GenericContainer<?> container, Runnable body) {
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(container.getContainerId()).exec();
        try {
            body.run();
        } finally {
            docker.unpauseContainerCmd(container.getContainerId()).exec();
        }
    }
}

package com.yorijori.common.event;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** 구독 스레드(스트림마다 하나)와 발행 스레드를 애플리케이션과 함께 시작하고 멈춘다. */
class EventWorkers implements SmartLifecycle {

    private static final long STOP_TIMEOUT_MS = 5_000;

    private final List<EventWorker> workers;
    private volatile boolean running;

    EventWorkers(List<EventWorker> workers) {
        this.workers = workers;
    }

    /** 설정이 빠졌거나 구독이 겹치면 시작하지 않고 바로 실패한다. */
    static EventWorkers create(EventProperties props, List<EventSubscription> subscriptions, StringRedisTemplate redis,
                               EventInbox inbox, EventOutbox outbox, TransactionTemplate tx) {
        if (!subscriptions.isEmpty() && (props.group() == null || props.group().isBlank())) {
            throw new IllegalStateException("이벤트를 구독하려면 events.group 설정이 필요합니다.");
        }
        Map<String, Map<String, EventSubscription>> byStream = new LinkedHashMap<>();
        for (EventSubscription subscription : subscriptions) {
            EventSubscription previous = byStream.computeIfAbsent(subscription.stream(), key -> new LinkedHashMap<>())
                    .putIfAbsent(subscription.eventType(), subscription);
            if (previous != null) {
                throw new IllegalStateException("같은 이벤트를 두 번 구독했습니다: stream=" + subscription.stream()
                        + ", eventType=" + subscription.eventType());
            }
            if (props.ignoredTypesOf(subscription.stream()).contains(subscription.eventType())) {
                throw new IllegalStateException("구독한 이벤트가 events.ignored에도 있습니다: stream="
                        + subscription.stream() + ", eventType=" + subscription.eventType());
            }
        }
        Map<String, String> routes = props.outbox().streams();
        routes.forEach((eventType, stream) -> {
            if (stream == null || stream.isBlank()) {
                throw new IllegalStateException("events.outbox.streams에 스트림 이름이 없습니다: " + eventType);
            }
        });
        Stream<EventWorker> subscribers = byStream.entrySet().stream()
                .map(entry -> new EventStreamSubscriber(redis, props, entry.getKey(), entry.getValue(), inbox, tx));
        Stream<EventWorker> publishers = props.outbox().enabled() && !routes.isEmpty()
                ? Stream.of(new EventOutboxPublisher(outbox, redis, props, tx)) : Stream.empty();
        return new EventWorkers(Stream.concat(subscribers, publishers).toList());
    }

    @Override
    public void start() {
        workers.forEach(EventWorker::start);
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        List<Thread> stopping = workers.stream().map(EventWorker::stop).filter(Objects::nonNull).toList();
        long deadline = System.currentTimeMillis() + STOP_TIMEOUT_MS;
        try {
            for (Thread thread : stopping) {
                thread.join(Math.max(1, deadline - System.currentTimeMillis()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}

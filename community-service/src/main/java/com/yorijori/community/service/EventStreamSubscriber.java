package com.yorijori.community.service;

import com.yorijori.community.dto.EventEnvelope;
import com.yorijori.community.exception.InvalidEventException;
import com.yorijori.community.exception.TemporaryFailureException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.TransactionException;
import tools.jackson.core.JacksonException;

/**
 * Redis Streams의 스트림 하나를 받은 순서대로 처리한다.
 *
 * <ul>
 *   <li>처리가 끝난 뒤에만 확인(XACK)한다. 확인하지 못한 이벤트는 다음 읽기나 재시작 뒤에 다시 받는다.
 *   <li>DB·Redis나 호출한 서비스의 장애는 풀릴 때까지 다시 시도한다. 고칠 수 없는 이벤트는 "{stream}:{group}:dead"로 옮기고 넘어간다.
 *   <li>같은 이벤트를 두 번 받을 수 있으므로 handler가 inbox_event로 중복을 막아야 한다.
 *   <li>handlers에 없는 eventType은 확인만 하고 넘어간다. 같은 그룹으로 구독자를 둘 만들면 서로의 이벤트를 넘겨 버리므로,
 *       한 스트림에서 여러 종류를 받을 때는 handlers에 함께 넣는다.
 * </ul>
 */
@Slf4j
public class EventStreamSubscriber implements SmartLifecycle {

    // spring.data.redis.timeout(2초)보다 짧아야 한다
    private static final Duration BLOCK = Duration.ofSeconds(1);
    private static final int BATCH_SIZE = 10;
    private static final int MAX_ATTEMPTS = 5;

    private final StreamOperations<String, String, String> streams;
    private final String stream;
    private final String group;
    private final Map<String, Consumer<EventEnvelope>> handlers;
    private final Duration retryDelay;

    private final Map<RecordId, Integer> attempts = new HashMap<>();
    private volatile Thread thread;

    public EventStreamSubscriber(StringRedisTemplate redis, String stream, String group, Duration retryDelay,
                                 Map<String, Consumer<EventEnvelope>> handlers) {
        this.streams = redis.opsForStream();
        this.stream = stream;
        this.group = group;
        this.retryDelay = retryDelay;
        this.handlers = Map.copyOf(handlers);
    }

    @Override
    public synchronized void start() {
        if (thread == null) {
            thread = new Thread(this::run, "event-" + stream);
            thread.start();
        }
    }

    @Override
    public synchronized void stop() {
        Thread stopping = thread;
        if (stopping == null) {
            return;
        }
        thread = null;
        stopping.interrupt();
        try {
            stopping.join(Duration.ofSeconds(5).toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return thread != null;
    }

    private void run() {
        boolean groupReady = false;
        while (thread == Thread.currentThread()) {
            try {
                if (!groupReady) {
                    createGroup();
                    groupReady = true;
                }
                for (MapRecord<String, String, String> message : read()) {
                    if (thread != Thread.currentThread()) {
                        return;
                    }
                    process(message);
                }
            } catch (RuntimeException e) {
                if (thread != Thread.currentThread()) {
                    return;
                }
                groupReady = false; // Redis가 비워졌을 수도 있어 그룹부터 다시 확인한다
                log.warn("이벤트 처리 실패, {}초 뒤 다시 시도: stream={}, 원인={}",
                        retryDelay.toSeconds(), stream, NestedExceptionUtils.getMostSpecificCause(e).toString());
                if (!sleep()) {
                    return;
                }
            }
        }
    }

    // consumer 이름을 그룹 이름으로 고정해, 재시작해도 이전에 확인하지 못한 이벤트를 그대로 이어받는다
    @SuppressWarnings("unchecked")
    private List<MapRecord<String, String, String>> read() {
        var consumer = org.springframework.data.redis.connection.stream.Consumer.from(group, group);
        var unacknowledged = streams.read(consumer, StreamReadOptions.empty().count(BATCH_SIZE),
                StreamOffset.create(stream, ReadOffset.from("0")));
        if (unacknowledged != null && !unacknowledged.isEmpty()) {
            return unacknowledged;
        }
        var fresh = streams.read(consumer, StreamReadOptions.empty().count(BATCH_SIZE).block(BLOCK),
                StreamOffset.create(stream, ReadOffset.lastConsumed()));
        return fresh == null ? List.of() : fresh;
    }

    private void process(MapRecord<String, String, String> message) {
        Map<String, String> fields = message.getValue();
        String eventType = fields == null ? null : fields.get("eventType");
        Consumer<EventEnvelope> handler = eventType == null ? null : handlers.get(eventType);
        if (handler != null) {
            try {
                handler.accept(EventEnvelope.from(fields));
            } catch (InvalidEventException | JacksonException | DataIntegrityViolationException e) {
                moveToDead(message, e);
            } catch (TemporaryFailureException | DataAccessResourceFailureException | TransientDataAccessException
                     | RecoverableDataAccessException | TransactionException e) {
                throw e; // 장애가 풀리면 처리할 수 있으므로 횟수를 세지 않는다
            } catch (RuntimeException e) {
                if (attempts.merge(message.getId(), 1, Integer::sum) < MAX_ATTEMPTS) {
                    throw e;
                }
                moveToDead(message, e);
            }
        }
        streams.acknowledge(stream, group, message.getId());
        attempts.remove(message.getId());
    }

    private void moveToDead(MapRecord<String, String, String> message, RuntimeException cause) {
        String deadStream = stream + ":" + group + ":dead";
        Map<String, String> fields = new HashMap<>(message.getValue());
        fields.put("originalId", message.getId().getValue());
        fields.put("error", cause.toString());
        streams.add(deadStream, fields);
        log.error("처리할 수 없는 이벤트를 {}로 옮김: id={}", deadStream, message.getId(), cause);
    }

    private void createGroup() {
        try {
            streams.createGroup(stream, ReadOffset.from("0"), group);
        } catch (RuntimeException e) {
            if (!String.valueOf(NestedExceptionUtils.getMostSpecificCause(e).getMessage()).contains("BUSYGROUP")) {
                throw e;
            }
        }
    }

    private boolean sleep() {
        try {
            Thread.sleep(retryDelay.toMillis());
            return true;
        } catch (InterruptedException e) {
            return false;
        }
    }
}

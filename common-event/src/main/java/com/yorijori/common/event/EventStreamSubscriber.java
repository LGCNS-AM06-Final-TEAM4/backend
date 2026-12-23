package com.yorijori.common.event;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamInfo.XInfoGroup;
import org.springframework.data.redis.connection.stream.StreamInfo.XInfoStream;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 스트림 하나를 받은 순서대로 처리하고, 처리가 끝난 뒤에만 ACK한다.
 *
 * <p>consumer 이름을 그룹 이름으로 고정한다. 태스크가 바뀌어도(hostname 변경) 확인하지 못한 이벤트를 바로 이어받고,
 * 옛 consumer가 그룹에 쌓이지 않는다. 배포 중 태스크 둘이 같은 이벤트를 함께 잡을 수 있지만, inbox 기록이
 * 한쪽을 기다리게 해서 한 번만 반영된다.
 *
 * <p>모르는 eventType은 새 버전이 보낸 것일 수 있어 ACK하지 않고 둔다. consumer 이름이 같으므로 새 태스크가 pending을
 * 읽을 때 그대로 이어받는다. 그동안 다른 이벤트는 계속 처리한다.
 */
class EventStreamSubscriber extends EventWorker {

    // spring.data.redis.timeout(2초)보다 짧아야 한다
    private static final Duration BLOCK = Duration.ofSeconds(1);
    private static final int BATCH_SIZE = 10;
    private static final int ERROR_MAX_LENGTH = 500;

    private final StreamOperations<String, String, String> streams;
    private final EventProperties props;
    private final String stream;
    private final String group;
    private final Map<String, EventSubscription> subscriptions;
    private final EventInbox inbox;
    private final TransactionTemplate tx;

    private final Map<RecordId, Integer> attempts = new HashMap<>();
    private final Map<RecordId, Long> held = new HashMap<>(); // 모르는 이벤트를 처음 본 때(nanoTime)
    private final Set<String> reportedTypes = new HashSet<>();
    private boolean groupReady;
    private boolean pendingChecked;
    private long pendingCheckedAt;
    private long reportedTrimmed;

    /** @param subscriptions eventType별 구독. 모두 같은 stream이어야 한다 */
    EventStreamSubscriber(StringRedisTemplate redis, EventProperties props, String stream,
                          Map<String, EventSubscription> subscriptions, EventInbox inbox, TransactionTemplate tx) {
        super("event-sub-" + stream, props.retryDelay());
        this.streams = redis.opsForStream();
        this.props = props;
        this.stream = stream;
        this.group = props.group();
        this.subscriptions = subscriptions;
        this.inbox = inbox;
        this.tx = tx;
    }

    @Override
    void work() {
        if (!groupReady) {
            createGroup();
            groupReady = true;
            reportedTrimmed = 0;
        }
        // 실패한 뒤에는 pending부터 끝까지 다시 처리해야 뒤 이벤트가 앞지르지 않는다.
        // 두고 있는 이벤트가 있으면 매번 다시 읽지 않게 간격을 둔다
        if (!pendingChecked || held.isEmpty()
                || System.nanoTime() - pendingCheckedAt >= props.retryDelay().toNanos()) {
            processPending();
        }
        if (active()) {
            warnIfTrimmedBeforeRead();
            processAll(read(ReadOffset.lastConsumed(), StreamReadOptions.empty().block(BLOCK)));
        }
    }

    @Override
    void reset() {
        groupReady = false; // Redis가 비워졌을 수도 있어 그룹부터 다시 확인한다
        pendingChecked = false;
    }

    /** ACK하지 않은 이벤트를 처음부터 끝까지 훑는다. 두기로 한 이벤트가 앞에 쌓여 있어도 그 뒤까지 본다. */
    private void processPending() {
        Set<RecordId> stillPending = new HashSet<>();
        String after = "0";
        List<MapRecord<String, String, String>> messages;
        while (!(messages = read(ReadOffset.from(after), StreamReadOptions.empty())).isEmpty()) {
            processAll(messages);
            if (!active()) {
                return;
            }
            messages.forEach(message -> stillPending.add(message.getId()));
            after = messages.get(messages.size() - 1).getId().getValue();
        }
        attempts.clear();
        held.keySet().retainAll(stillPending); // 다른 태스크가 처리한 것은 잊는다
        pendingChecked = true;
        pendingCheckedAt = System.nanoTime();
    }

    private void processAll(List<MapRecord<String, String, String>> messages) {
        for (MapRecord<String, String, String> message : messages) {
            if (!active()) {
                return;
            }
            process(message);
        }
    }

    @SuppressWarnings("unchecked") // 제네릭 가변 인자
    private List<MapRecord<String, String, String>> read(ReadOffset offset, StreamReadOptions options) {
        List<MapRecord<String, String, String>> messages = streams.read(Consumer.from(group, group),
                options.count(BATCH_SIZE), StreamOffset.create(stream, offset));
        return messages == null ? List.of() : messages;
    }

    private void process(MapRecord<String, String, String> message) {
        Map<String, String> fields = message.getValue();
        if (fields == null || fields.isEmpty()) {
            log.warn("ACK 전에 길이 제한으로 잘린 이벤트. 발행 서비스에 재발행을 요청해야 함: stream={}, group={}, streamId={}",
                    stream, group, message.getId());
            acknowledge(message);
            return;
        }
        String eventType = fields.get("eventType");
        EventSubscription subscription = subscriptions.get(eventType);
        if (subscription == null && eventType != null && !eventType.isBlank()) {
            if (!props.ignoredTypesOf(stream).contains(eventType)) {
                if (!holdExpired(message.getId(), eventType)) {
                    return;
                }
                moveToDead(message, new InvalidEventException("모르는 eventType. 구독에도 events.ignored에도 없음"));
            }
            acknowledge(message);
            return;
        }
        try {
            deliver(subscription, EventEnvelope.from(fields));
        } catch (Throwable e) {
            if (!active() || Failures.isOutage(e)) {
                throw e;
            }
            if (!Failures.isPermanent(e)
                    && attempts.merge(message.getId(), 1, Integer::sum) < props.maxAttempts()) {
                throw e; // 뒤 이벤트가 앞지르지 않게 여기서 멈추고, 다음 바퀴에 이 이벤트부터 다시 한다
            }
            moveToDead(message, e);
        }
        acknowledge(message);
    }

    /** 처음 보는 이벤트면 지금부터 시간을 잰다. 태스크가 다시 뜨면 처음부터 다시 재므로 일찍 격리하는 일은 없다. */
    private boolean holdExpired(RecordId id, String eventType) {
        if (reportedTypes.add(eventType)) {
            log.warn("모르는 이벤트를 ACK하지 않고 둠. 새 버전이 받을 이벤트가 아니면 events.ignored에 적어야 함: "
                    + "stream={}, group={}, eventType={}, {}분 뒤 격리", stream, group, eventType,
                    props.unknownHold().toMinutes());
        }
        long now = System.nanoTime();
        Long since = held.putIfAbsent(id, now);
        return now - (since == null ? now : since) >= props.unknownHold().toNanos();
    }

    private void deliver(EventSubscription subscription, EventEnvelope event) {
        if (subscription.selfManaged()) {
            subscription.handler().handle(event);
            return;
        }
        tx.executeWithoutResult(status -> {
            if (inbox.markProcessed(subscription.consumerName(), subscription.sourceService(), event)) {
                subscription.handler().handle(event);
            } else {
                log.info("이미 처리한 이벤트 무시: consumer={}, eventId={}", subscription.consumerName(), event.eventId());
            }
        });
    }

    private void acknowledge(MapRecord<String, String, String> message) {
        streams.acknowledge(stream, group, message.getId());
        attempts.remove(message.getId());
        held.remove(message.getId());
    }

    private void moveToDead(MapRecord<String, String, String> message, Throwable cause) {
        String deadStream = props.deadStreamOf(stream);
        String error = Failures.summary(cause); // 원래 메시지에는 행의 값이 들어갈 수 있다
        Map<String, String> fields = new LinkedHashMap<>(message.getValue());
        fields.put("originalId", message.getId().getValue());
        fields.put("error", error.substring(0, Math.min(error.length(), ERROR_MAX_LENGTH)));
        streams.add(deadStream, fields, XAddOptions.maxlen(props.deadMaxLen()).approximateTrimming(true));
        log.error("처리할 수 없는 이벤트를 {}로 옮김: streamId={}, eventType={}, eventId={}, 원인={}", deadStream,
                message.getId(), fields.get("eventType"), fields.get("eventId"), error);
    }

    /**
     * 읽기도 전에 길이 제한으로 잘린 이벤트를 찾는다. 이런 이벤트는 pending에도 남지 않아 그냥 두면 흔적 없이 사라진다.
     * eventId는 본문과 함께 사라졌으므로 앞뒤 stream ID(앞부분이 발행 시각 ms)를 남겨 그 구간을 재발행할 수 있게 한다.
     * 확인과 읽기 사이의 아주 짧은 틈에 잘린 것은 잡지 못할 수 있다.
     */
    private void warnIfTrimmedBeforeRead() {
        XInfoStream info = streams.info(stream);
        long trimmed = number(info.getRaw().get("entries-added")) - info.streamLength();
        if (trimmed <= reportedTrimmed) {
            return;
        }
        XInfoGroup me = streams.groups(stream).stream().filter(g -> group.equals(g.groupName())).findFirst()
                .orElseThrow(() -> new IllegalStateException("consumer group이 사라짐: " + group));
        String firstId = info.streamLength() == 0 ? null : info.firstEntryId();
        if (firstId != null && !isBefore(me.lastDeliveredId(), firstId)) {
            return; // 읽은 자리가 아직 남아 있으면 그 뒤도 잘리지 않았다
        }
        long lost = trimmed - Math.max(number(me.getRaw().get("entries-read")), reportedTrimmed);
        if (lost > 0) {
            log.warn("읽기 전에 길이 제한으로 잘린 이벤트 {}건. 발행 서비스에 이 구간의 재발행을 요청해야 함: "
                            + "stream={}, group={}, 마지막으로 읽은 streamId={}, 남아 있는 첫 streamId={}",
                    lost, stream, group, me.lastDeliveredId(), firstId);
        }
        reportedTrimmed = trimmed;
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0;
    }

    private static boolean isBefore(String left, String right) {
        RecordId a = RecordId.of(left);
        RecordId b = RecordId.of(right);
        int byTime = Long.compare(a.getTimestamp(), b.getTimestamp());
        return byTime != 0 ? byTime < 0 : a.getSequence() < b.getSequence();
    }

    private void createGroup() {
        try {
            streams.createGroup(stream, ReadOffset.from("0"), group); // 스트림이 없으면 같이 만든다
        } catch (RuntimeException e) {
            if (!String.valueOf(NestedExceptionUtils.getMostSpecificCause(e).getMessage()).contains("BUSYGROUP")) {
                throw e;
            }
        }
    }
}

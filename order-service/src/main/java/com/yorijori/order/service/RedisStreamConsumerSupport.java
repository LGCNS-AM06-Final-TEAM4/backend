package com.yorijori.order.service;

import com.yorijori.order.domain.InvalidEventException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.TransactionException;
import tools.jackson.core.JacksonException;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Redis Streams 구독기 공통 기반 (EVT-005, EVT-006, EVT-001 공용).
 * - 스레드 1개로 받은 순서대로 처리하고, 끝난 뒤에만 XACK한다
 * - 미처리(0)를 먼저 회수하고, 1분 이상 멈춘 다른 인스턴스의 pending도 claim해 이어서 처리한다
 * - DB 일시 장애는 3초마다 재시도, 잘못된 형식·값이거나 5회 연속 실패한 이벤트는 '{stream}:dead'로 격리한다
 *   (':dead'는 events.dead-max-len으로 길이 제한)
 * - 처리 전에 발행 쪽 MAXLEN으로 잘린 이벤트는 ERROR 로그로 남긴다 (재발행은 발행 서비스 outbox에서)
 * - Redis가 꺼져 있어도 API는 정상 동작하며, 복구되면 자동으로 다시 연결한다
 */
public abstract class RedisStreamConsumerSupport implements SmartLifecycle {

    /** spring.data.redis.timeout(2초)보다 짧아야 한다. */
    private static final Duration BLOCK = Duration.ofSeconds(1);
    private static final Duration CLAIM_IDLE = Duration.ofMinutes(1);
    private static final int MAX_ATTEMPTS = 5;

    private final Logger log = LoggerFactory.getLogger(getClass());
    private final StreamOperations<String, String, String> streams;
    private final String label;
    private final String threadName;
    private final String stream;
    private final String eventType;
    private final String group;
    private final String consumerName;

    private volatile boolean running;
    private Thread thread;
    /** '{stream}:dead' 길이 상한 (events.dead-max-len). 격리 이벤트는 로그에도 남는다. 0 이하면 자르지 않는다. */
    private long deadMaxLen = 10_000;

    @Value("${events.dead-max-len:10000}")
    void setDeadMaxLen(long deadMaxLen) {
        this.deadMaxLen = deadMaxLen;
    }

    protected RedisStreamConsumerSupport(StringRedisTemplate redis, String label, String threadName,
                                         String stream, String eventType, String group) {
        this.streams = redis.opsForStream();
        this.label = label;
        this.threadName = threadName;
        this.stream = stream;
        this.eventType = eventType;
        this.group = group;
        this.consumerName = hostName();
    }

    /** 공통 봉투(envelope)와 payload JSON 문자열을 받아 도메인 핸들러로 넘긴다. */
    protected abstract void handleMessage(Map<String, String> envelope, String payload);

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        thread = new Thread(this::loop, threadName);
        thread.start();
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void loop() {
        boolean ready = false;
        boolean warned = false;
        long nextClaim = 0;
        while (running) {
            try {
                if (!ready) {
                    createGroup();
                    ready = true;
                    warned = false;
                    log.info("{} 구독 시작: stream={}, group={}, consumer={}", label, stream, group, consumerName);
                }
                if (System.currentTimeMillis() >= nextClaim) {
                    claimAbandoned();
                    nextClaim = System.currentTimeMillis() + CLAIM_IDLE.toMillis();
                }
                // 받아 놓고 끝내지 못한 것 먼저, 없으면 새 이벤트
                List<MapRecord<String, String, String>> records = read(ReadOffset.from("0"));
                if (records == null || records.isEmpty()) {
                    records = read(ReadOffset.lastConsumed());
                }
                if (records != null) {
                    for (MapRecord<String, String, String> r : records) {
                        if (!running) break;
                        process(r);
                    }
                }
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                if (!running) return;
                ready = false; // 연결이 끊겼거나 Redis가 비워졌을 수 있어 그룹부터 다시 확인
                if (!warned) {
                    log.warn("{} Redis 연결 문제, 3초마다 다시 시도: {}", label, rootMessage(e));
                    warned = true;
                }
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    @SuppressWarnings("unchecked") // 제네릭 가변 인자
    private List<MapRecord<String, String, String>> read(ReadOffset offset) {
        return streams.read(Consumer.from(group, consumerName), StreamReadOptions.empty().count(10).block(BLOCK),
                StreamOffset.create(stream, offset));
    }

    /** 한 건을 끝까지 처리한다. 순서가 바뀌지 않게 성공하거나 격리할 때까지 다음으로 넘어가지 않는다. */
    private void process(MapRecord<String, String, String> r) throws InterruptedException {
        Map<String, String> body = r.getValue();
        if (body == null || body.isEmpty()) {
            // 확인(ACK) 전에 발행 쪽 MAXLEN으로 잘려 본문이 사라진 이벤트. 처리하지 못했으니 조용히 넘기지 않고 남긴다.
            // eventId는 본문과 함께 사라져 stream ID로 남긴다. 발행 서비스가 outbox에서 같은 eventId로 다시 보내면
            // inbox가 중복을 거르고 처리한다.
            log.error("{} 처리 전에 잘린 이벤트 (발행 서비스에 재발행 요청 필요): stream={}, streamId={}",
                    label, stream, r.getId());
            ack(r.getId());
            return;
        }
        if (!eventType.equals(body.get("eventType"))) {
            log.warn("{} stream의 다른 이벤트 건너뜀: id={}, eventType={}", label, r.getId(), body.get("eventType"));
            ack(r.getId());
            return;
        }
        int attempts = 0;
        while (running) {
            try {
                String payload = body.get("payload");
                if (payload == null) {
                    throw new InvalidEventException("payload 없음");
                }
                handleMessage(body, payload);
                ack(r.getId());
                return;
            } catch (InvalidEventException | JacksonException e) {
                moveToDead(r, e);
                return;
            } catch (RedisConnectionFailureException | RedisSystemException | QueryTimeoutException e) {
                throw e; // 확인(XACK) 실패 등: 다시 연결되면 재처리하고 inbox가 중복을 막는다
            } catch (DataAccessResourceFailureException | TransientDataAccessException | RecoverableDataAccessException
                     | TransactionException e) {
                log.warn("{} DB 문제로 3초 뒤 다시 시도: id={}, {}", label, r.getId(), rootMessage(e));
            } catch (RuntimeException e) {
                if (++attempts >= MAX_ATTEMPTS) {
                    moveToDead(r, e);
                    return;
                }
                log.warn("{} 처리 실패 {}/{}: id={}", label, attempts, MAX_ATTEMPTS, r.getId(), e);
            }
            Thread.sleep(3000);
        }
    }

    private void ack(RecordId id) {
        streams.acknowledge(stream, group, id);
    }

    private void moveToDead(MapRecord<String, String, String> r, Exception e) {
        Map<String, String> dead = new LinkedHashMap<>(r.getValue());
        dead.put("originalId", r.getId().getValue());
        dead.put("error", String.valueOf(e.getMessage()));
        streams.add(stream + ":dead", dead, OutboxPublisher.addOptions(deadMaxLen));
        ack(r.getId());
        log.error("{} 처리할 수 없어 {}:dead 로 옮김: id={}, {}", label, stream, r.getId(), e.getMessage());
    }

    private void createGroup() {
        try {
            streams.createGroup(stream, ReadOffset.from("0"), group);
        } catch (RuntimeException e) {
            if (!rootMessage(e).contains("BUSYGROUP")) { // 이미 있음
                throw e;
            }
        }
    }

    /** 사라진 서버가 받아만 놓고 끝내지 못한 이벤트를 가져온다 (ECS는 다시 뜨면 hostname이 바뀐다). */
    private void claimAbandoned() {
        for (PendingMessage p : streams.pending(stream, group, Range.unbounded(), 100)) {
            if (!p.getConsumerName().equals(consumerName)
                    && p.getElapsedTimeSinceLastDelivery().compareTo(CLAIM_IDLE) > 0) {
                streams.claim(stream, group, consumerName, CLAIM_IDLE, p.getId());
            }
        }
    }

    private static String rootMessage(Throwable e) {
        while (e.getCause() != null && e.getCause() != e) e = e.getCause();
        return String.valueOf(e.getMessage());
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "order-service";
        }
    }
}

package com.yorijori.common.event;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 PostgreSQL 18 · Valkey 8.1로 확인한다. Docker가 없으면 건너뛴다.
 * 테스트마다 새 스키마와 그 스키마 권한만 있는 계정, 새 스트림을 쓴다.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
abstract class EventTestSupport {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

    @Container
    static final GenericContainer<?> VALKEY = new GenericContainer<>("valkey/valkey:8.1-alpine").withExposedPorts(6379);

    /** 5개 서비스의 V2 마이그레이션과 같은 컬럼. applied는 업무 데이터 역할을 한다. */
    private static final String TABLES = """
            CREATE TABLE inbox_event (
                consumer_name VARCHAR(100) NOT NULL, event_id VARCHAR(64) NOT NULL,
                source_service VARCHAR(30) NOT NULL, aggregate_id VARCHAR(64) NOT NULL,
                aggregate_revision BIGINT NOT NULL, processed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY (consumer_name, event_id));
            CREATE TABLE outbox_event (
                event_id VARCHAR(64) NOT NULL PRIMARY KEY, event_type VARCHAR(100) NOT NULL,
                aggregate_type VARCHAR(60) NOT NULL, aggregate_id VARCHAR(64) NOT NULL,
                aggregate_revision BIGINT NOT NULL, schema_version VARCHAR(30) NOT NULL, payload JSONB NOT NULL,
                occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP, published_at TIMESTAMPTZ NULL,
                attempt_count INT NOT NULL DEFAULT 0);
            CREATE TABLE applied (seq BIGSERIAL PRIMARY KEY, event_id VARCHAR(64) NOT NULL, revision BIGINT NOT NULL);
            """;

    private final List<Runnable> cleanups = new ArrayList<>();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    /** 테스트마다 다른 이름 */
    final String name = "t" + UUID.randomUUID().toString().substring(0, 8);
    final String stream = name + "-events";
    final String group = name + "-group";
    final String dead = stream + ":" + group + ":dead";

    Service service;

    @BeforeEach
    void setUp() {
        appender.list = new CopyOnWriteArrayList<>();
        appender.start();
        logger().addAppender(appender);
        service = new Service(name);
    }

    @AfterEach
    void tearDown() {
        for (int i = cleanups.size() - 1; i >= 0; i--) {
            cleanups.get(i).run();
        }
        logger().detachAppender(appender);
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger("com.yorijori.common.event");
    }

    List<String> logs(String level) {
        return appender.list.stream().filter(e -> e.getLevel().toString().equals(level))
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** 모든 수준의 로그. 예외를 통째로 남겼다면 그 메시지까지 */
    String allLogs() {
        return appender.list.stream()
                .map(e -> e.getFormattedMessage() + ThrowableProxyUtil.asString(e.getThrowableProxy()))
                .collect(Collectors.joining("\n"));
    }

    /** 자기 스키마 계정으로 붙은 서비스 하나. start()를 두 번 부르면 태스크 둘이 된다. */
    class Service {

        final JdbcClient jdbc;
        final TransactionTemplate tx;
        final StringRedisTemplate redis;
        final StreamOperations<String, String, String> streams;
        final EventInbox inbox;
        final EventOutbox outbox;

        Service(String schema) {
            try (HikariDataSource admin = dataSource(POSTGRES.getUsername(), "public")) {
                JdbcClient jdbcAdmin = JdbcClient.create(admin);
                jdbcAdmin.sql("CREATE ROLE " + schema + "_svc LOGIN PASSWORD '" + POSTGRES.getPassword() + "'").update();
                jdbcAdmin.sql("CREATE SCHEMA " + schema + " AUTHORIZATION " + schema + "_svc").update();
            }
            HikariDataSource dataSource = dataSource(schema + "_svc", schema);
            cleanups.add(dataSource::close);
            jdbc = JdbcClient.create(dataSource);
            jdbc.sql(TABLES).update();
            tx = new TransactionTemplate(new JdbcTransactionManager(dataSource));

            LettuceConnectionFactory factory = new LettuceConnectionFactory(
                    new RedisStandaloneConfiguration(VALKEY.getHost(), VALKEY.getMappedPort(6379)),
                    LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(2)).build());
            factory.afterPropertiesSet();
            factory.start();
            cleanups.add(factory::destroy);
            redis = new StringRedisTemplate(factory);
            streams = redis.opsForStream();
            inbox = new EventInbox(jdbc);
            outbox = new EventOutbox(jdbc, JsonMapper.shared());
        }

        private HikariDataSource dataSource(String user, String schema) {
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl("jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/"
                    + POSTGRES.getDatabaseName() + "?currentSchema=" + schema + "&socketTimeout=2&connectTimeout=2");
            config.setUsername(user);
            config.setPassword(POSTGRES.getPassword());
            config.setConnectionTimeout(2000);
            config.setMaximumPoolSize(4);
            config.setMinimumIdle(0);
            return new HikariDataSource(config);
        }

        /** 태스크 하나를 띄운다. */
        EventWorkers start(EventProperties props, EventSubscription... subscriptions) {
            EventWorkers workers = EventWorkers.create(props, List.of(subscriptions), redis, inbox, outbox, tx);
            workers.start();
            cleanups.add(workers::stop);
            return workers;
        }

        EventOutboxPublisher publisher(EventProperties props) {
            return new EventOutboxPublisher(outbox, redis, props, tx);
        }

        /** 처리한 이벤트를 applied에 남기는 구독 */
        EventSubscription recording(String eventType) {
            return EventSubscription.of(stream, eventType, "consumer." + eventType, "test", this::apply);
        }

        void apply(EventEnvelope event) {
            jdbc.sql("INSERT INTO applied (event_id, revision) VALUES (?, ?)")
                    .params(event.eventId(), event.aggregateRevision()).update();
        }

        List<Long> appliedRevisions() {
            return jdbc.sql("SELECT revision FROM applied ORDER BY seq").query(Long.class).list();
        }

        String append(String eventType, long revision) {
            return tx.execute(status -> outbox.append(eventType, "sample", "a1", revision, "sample.v1",
                    OffsetDateTime.parse("2026-12-22T00:00:00Z").plusSeconds(revision), Map.of("n", revision)));
        }

        Map<String, Object> outboxRow(String eventId) {
            return jdbc.sql("SELECT * FROM outbox_event WHERE event_id = ?").param(eventId).query().singleRow();
        }

        /** 발행기를 거치지 않고 스트림에 바로 넣는다. */
        void send(String eventType, String eventId, long revision) {
            streams.add(stream, fields(eventType, eventId, revision));
        }

        List<MapRecord<String, String, String>> messages(String stream) {
            return streams.range(stream, Range.unbounded());
        }

        long pending() {
            return streams.pending(stream, group).getTotalPendingMessages();
        }
    }

    static Map<String, String> fields(String eventType, String eventId, long revision) {
        return new HashMap<>(new EventEnvelope(eventId, eventType, "sample", "a1", revision, "sample.v1",
                OffsetDateTime.parse("2026-12-22T00:00:00Z"), "{\"n\":" + revision + "}").toFields());
    }

    /** 기본값에서 테스트용 이름과 짧은 간격만 바꾼 설정 */
    EventProperties props(Map<String, String> routes) {
        return props(routes, Map.of());
    }

    EventProperties props(Map<String, String> routes, Map<String, Long> maxLenByStream) {
        return props(routes, maxLenByStream, Set.of(), Duration.ofMinutes(30));
    }

    /** @param ignoredTypes 이 서비스가 일부러 받지 않는 eventType */
    EventProperties props(Set<String> ignoredTypes, Duration unknownHold) {
        return props(Map.of(), Map.of(), ignoredTypes, unknownHold);
    }

    private EventProperties props(Map<String, String> routes, Map<String, Long> maxLenByStream,
                                  Set<String> ignoredTypes, Duration unknownHold) {
        return new EventProperties(true, group, Duration.ofMillis(100), 3, Map.of(stream, ignoredTypes), unknownHold,
                10_000, maxLenByStream, 1_000, "{stream}:{group}:dead",
                new EventProperties.Outbox(true, Duration.ofMillis(50), 50, 3, routes));
    }

    static void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("기다리다 시간 초과: " + what).isLessThan(deadline);
            sleep(50);
        }
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}

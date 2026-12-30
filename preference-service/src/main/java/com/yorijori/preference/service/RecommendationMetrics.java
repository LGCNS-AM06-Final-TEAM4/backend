package com.yorijori.preference.service;

import com.yorijori.preference.service.RecommendationFailure.Kind;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Locale;
import org.springframework.stereotype.Component;

/** 태그는 아래 열거형 값과 탐색 모드만 쓴다. 사용자·세션·상품 ID를 받는 메서드를 두지 않는다. */
@Component
class RecommendationMetrics {
    enum Trigger { BACKGROUND, REQUEST, SCOPE }
    enum Outcome { SUCCESS, FAILURE, TIMEOUT }
    enum Aggregation { REBUILD, REFRESH }

    static final String CALCULATION = "preference.recommendation.calculation";
    static final String PUBLICATION = "preference.recommendation.publication";
    static final String ACTION_PUBLICATION = "preference.recommendation.action.publication";
    static final String FAILURES = "preference.recommendation.failures";
    static final String DISCARDED = "preference.recommendation.discarded";
    static final String RETRIES = "preference.recommendation.retries";
    static final String ABANDONED = "preference.recommendation.abandoned";
    static final String AGGREGATION = "preference.activity.aggregation";
    static final String REJECTED = "rejected";

    private static final Duration[] BUCKETS = {Duration.ofMillis(25),Duration.ofMillis(50),Duration.ofMillis(100),
            Duration.ofMillis(200),Duration.ofMillis(500),Duration.ofSeconds(1),Duration.ofSeconds(3),Duration.ofSeconds(10)};
    private final MeterRegistry registry;

    RecommendationMetrics(MeterRegistry registry) {
        this.registry = registry;
        // 아직 발생하지 않은 실패도 0으로 조회되게 미리 등록한다.
        for (var trigger : Trigger.values()) {
            registry.counter(DISCARDED,"trigger",tag(trigger));
            for (var kind : Kind.values()) {
                if (kind!=Kind.STALE) registry.counter(FAILURES,"trigger",tag(trigger),"reason",tag(kind));
            }
        }
        for (var kind : Kind.values()) {
            if (kind.retryable) registry.counter(RETRIES,"reason",tag(kind));
            registry.counter(ABANDONED,"reason",tag(kind));
        }
        registry.counter(ABANDONED,"reason",REJECTED);
    }

    void calculated(Trigger trigger, String mode, Outcome outcome, long nanos) {
        record(CALCULATION,Tags.of("trigger",tag(trigger),"mode",mode(mode),"outcome",tag(outcome)),nanos);
    }

    void published(Trigger trigger, String mode, long nanos) {
        record(PUBLICATION,Tags.of("trigger",tag(trigger),"mode",mode(mode)),nanos);
    }

    void actionPublished(long nanos) {
        record(ACTION_PUBLICATION,Tags.empty(),nanos);
    }

    void aggregated(Aggregation type, Outcome outcome, long nanos) {
        record(AGGREGATION,Tags.of("type",tag(type),"outcome",tag(outcome)),nanos);
    }

    /** 상태가 바뀌어 버린 결과는 실패가 아니라 폐기로 센다. */
    void failed(Trigger trigger, Kind kind) {
        if (kind==Kind.STALE) registry.counter(DISCARDED,"trigger",tag(trigger)).increment();
        else registry.counter(FAILURES,"trigger",tag(trigger),"reason",tag(kind)).increment();
    }

    void retried(Kind kind) { registry.counter(RETRIES,"reason",tag(kind)).increment(); }
    void abandoned(Kind kind) { registry.counter(ABANDONED,"reason",tag(kind)).increment(); }
    void rejected() { registry.counter(ABANDONED,"reason",REJECTED).increment(); }

    private void record(String name, Tags tags, long nanos) {
        Timer.builder(name).tags(tags).serviceLevelObjectives(BUCKETS).register(registry).record(Duration.ofNanos(nanos));
    }

    private static String mode(String mode) { return "PERSONAL".equals(mode) ? "personal" : "popular"; }
    private static String tag(Enum<?> value) { return value.name().toLowerCase(Locale.ROOT); }
}

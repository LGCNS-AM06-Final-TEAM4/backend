package com.yorijori.preference.service;

import static com.yorijori.preference.service.RecommendationFailure.Kind.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.config.RecommendationProperties;
import com.yorijori.preference.exception.OnboardingErrorCode;
import com.yorijori.preference.exception.SwipeErrorCode;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.service.RecommendationFailure.Kind;
import com.yorijori.preference.service.RecommendationFailure.Phase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** DB 없이 재시도 상태만 확인한다. 실제 발행과 카드 보존은 RecommendationStabilityPostgresTest가 맡는다. */
class RecommendationRetryTest {
    private final HomeService service = mock(HomeService.class);
    private final HomeRepository home = mock(HomeRepository.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private RecommendationQueue queue;

    @SuppressWarnings("unchecked")
    private void start(Duration... delays) {
        ObjectProvider<HomeService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(service);
        queue = new RecommendationQueue(home,provider,new RecommendationProperties(List.of(delays),null,null),
                new RecommendationMetrics(registry));
        ReflectionTestUtils.setField(queue,"enabled",true);
    }

    @AfterEach
    void close() {
        if (queue!=null) queue.close();
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization();
    }

    private double count(String name, String reason) {
        return registry.get(name).tag("reason",reason).counter().count();
    }

    private void finished() { await().atMost(5,TimeUnit.SECONDS).until(queue::idle); }

    private static RecommendationFailure failure(Kind kind) { return new RecommendationFailure(kind,null); }

    @Test
    void initialPolicyIsTwoRetriesAndCanBeReplacedByConfiguration() {
        var initial = RecommendationProperties.defaults();
        assertThat(initial.retryDelays()).containsExactly(Duration.ofMillis(100),Duration.ofMillis(300));
        assertThat(initial.warning()).hasMillis(100);
        assertThat(initial.budget()).hasMillis(500);
        var bound = new Binder(new MapConfigurationPropertySource(Map.of(
                "preference.recommendation.retry-delays","20ms,1s","preference.recommendation.warning","50ms",
                "preference.recommendation.budget","2s"))).bind("preference.recommendation",RecommendationProperties.class).get();
        assertThat(bound).isEqualTo(new RecommendationProperties(
                List.of(Duration.ofMillis(20),Duration.ofSeconds(1)),Duration.ofMillis(50),Duration.ofSeconds(2)));
        assertThatThrownBy(() -> new RecommendationProperties(null,Duration.ofSeconds(1),Duration.ofMillis(500)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RecommendationProperties(List.of(Duration.ofMillis(-1)),null,null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sameCodeIsClassifiedByWhereTheCalculationStopped() {
        var notReady = new BusinessException(SwipeErrorCode.CARDS_NOT_READY);
        assertThat(RecommendationFailure.classify(Phase.READ,notReady)).isEqualTo(PERMANENT);
        assertThat(RecommendationFailure.classify(Phase.CALCULATE,notReady)).isEqualTo(TRANSIENT);
        assertThat(RecommendationFailure.classify(Phase.PUBLISH,notReady)).isEqualTo(STALE);
        for (var code : List.of(SwipeErrorCode.STALE_REVISION,SwipeErrorCode.STALE_SCOPE,SwipeErrorCode.STALE_EPOCH)) {
            assertThat(RecommendationFailure.classify(Phase.PUBLISH,new BusinessException(code))).isEqualTo(STALE);
        }
        for (var phase : Phase.values()) {
            assertThat(RecommendationFailure.classify(phase,new BusinessException(OnboardingErrorCode.SAVE_RESULT_UNKNOWN)))
                    .isEqualTo(TRANSIENT);
            assertThat(RecommendationFailure.classify(phase,new QueryTimeoutException("lock"))).isEqualTo(TRANSIENT);
            assertThat(RecommendationFailure.classify(phase,new BusinessException(OnboardingErrorCode.SAVE_FAILED)))
                    .isEqualTo(PERMANENT);
            assertThat(RecommendationFailure.classify(phase,new BusinessException(CommonErrorCode.UNAUTHORIZED)))
                    .isEqualTo(PERMANENT);
            assertThat(RecommendationFailure.classify(phase,new NullPointerException())).isEqualTo(PERMANENT);
        }
    }

    @Test
    void initialPolicyWaitsBeforeEachRetryAndThenSucceeds() {
        var policy = RecommendationProperties.defaults().retryDelays();
        start(policy.toArray(Duration[]::new));
        var times = Collections.synchronizedList(new ArrayList<Long>());
        doAnswer(call -> {
            times.add(System.nanoTime());
            if (times.size()<3) throw failure(TRANSIENT);
            return null;
        }).when(service).refresh("a");
        queue.submit("a");
        finished();
        assertThat(times).hasSize(3);
        assertThat(Duration.ofNanos(times.get(1)-times.get(0))).isGreaterThanOrEqualTo(policy.get(0));
        assertThat(Duration.ofNanos(times.get(2)-times.get(1))).isGreaterThanOrEqualTo(policy.get(1));
        assertThat(count(RecommendationMetrics.RETRIES,"transient")).isEqualTo(2);
        assertThat(count(RecommendationMetrics.ABANDONED,"transient")).isZero();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void onlyRetryableFailuresAreRepeatedAndTheLimitHolds(Kind kind) {
        start(Duration.ofMillis(5),Duration.ofMillis(5));
        doThrow(failure(kind)).when(service).refresh("a");
        queue.submit("a");
        finished();
        verify(service,times(kind==PERMANENT ? 1 : 3)).refresh("a");
        assertThat(count(RecommendationMetrics.ABANDONED,kind.name().toLowerCase(Locale.ROOT))).isOne();
        // 중단은 그 요청에만 적용된다. 다음 요청은 처음부터 다시 시도한다.
        doNothing().when(service).refresh("a");
        queue.submit("a");
        finished();
        verify(service,times(kind==PERMANENT ? 2 : 4)).refresh("a");
    }

    @Test
    void unknownDefectIsNotRepeated() {
        start(Duration.ofMillis(5));
        doThrow(new IllegalStateException("defect")).when(service).refresh("a");
        queue.submit("a");
        finished();
        verify(service).refresh("a");
        assertThat(count(RecommendationMetrics.ABANDONED,"permanent")).isOne();
    }

    @Test
    void waitingRetriesDoNotHoldWorkersAndNewChangeReplacesTheWait() throws Exception {
        start(Duration.ofMinutes(10));
        var failed = new CountDownLatch(3);
        doAnswer(call -> { failed.countDown(); throw failure(TRANSIENT); }).when(service).refresh(anyString());
        var other = new CountDownLatch(1);
        doAnswer(call -> { other.countDown(); return null; }).when(service).refresh("other");
        // 작업자는 둘이다. 셋이 모두 대기해도 다른 사용자는 바로 계산한다.
        for (var user : List.of("a","b","c")) queue.submit(user);
        assertThat(failed.await(5,TimeUnit.SECONDS)).isTrue();
        await().atMost(5,TimeUnit.SECONDS).until(() -> count(RecommendationMetrics.RETRIES,"transient")==3);
        queue.submit("other");
        assertThat(other.await(5,TimeUnit.SECONDS)).isTrue();

        var latest = new CountDownLatch(1);
        doAnswer(call -> { latest.countDown(); return null; }).when(service).refresh("a");
        queue.submit("a");
        assertThat(latest.await(5,TimeUnit.SECONDS)).isTrue();
        verify(service,times(2)).refresh("a");
        assertThat(queue.idle()).isFalse();
    }

    @Test
    void changeDuringFailingCalculationStartsOverWithFullRetries() throws Exception {
        start(Duration.ofMillis(5));
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        doAnswer(call -> {
            // 첫 요청의 마지막 재시도 중에 변경이 들어온다.
            if (calls.incrementAndGet()==2) {
                started.countDown();
                assertThat(release.await(5,TimeUnit.SECONDS)).isTrue();
            }
            throw failure(STALE);
        }).when(service).refresh("a");
        queue.submit("a");
        assertThat(started.await(5,TimeUnit.SECONDS)).isTrue();
        queue.submit("a");
        release.countDown();
        finished();
        assertThat(calls.get()).isEqualTo(4);
        assertThat(count(RecommendationMetrics.ABANDONED,"stale")).isOne();
    }

    @Test
    void saturationAndShutdownNeverFailTheCallerAndLeaveNoStuckUser() throws Exception {
        start();
        var release = new CountDownLatch(1);
        var busy = new CountDownLatch(2);
        doAnswer(call -> {
            busy.countDown();
            assertThat(release.await(10,TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(service).refresh(anyString());
        for (int i=0;i<2;i++) queue.submit("busy"+i);
        assertThat(busy.await(5,TimeUnit.SECONDS)).isTrue();
        for (int i=0;i<256;i++) queue.submit("queued"+i);
        assertThatCode(() -> queue.submit("overflow")).doesNotThrowAnyException();
        assertThat(count(RecommendationMetrics.ABANDONED,"rejected")).isOne();
        release.countDown();
        finished();
        verify(service,never()).refresh("overflow");
        queue.submit("overflow");
        finished();
        verify(service).refresh("overflow");

        queue.close();
        assertThatCode(() -> queue.submit("late")).doesNotThrowAnyException();
        assertThat(queue.idle()).isTrue();
    }

    private void commit(Runnable work) {
        TransactionSynchronizationManager.initSynchronization();
        work.run();
        var hooks = TransactionSynchronizationManager.getSynchronizations();
        hooks.forEach(h -> h.beforeCommit(false));
        TransactionSynchronizationManager.clearSynchronization();
        hooks.forEach(TransactionSynchronization::afterCommit);
    }

    @Test
    void onlyConfirmedActionsStartThePublicationClockAndEarliestWins() throws Exception {
        start();
        var release = new CountDownLatch(1);
        doAnswer(call -> { assertThat(release.await(10,TimeUnit.SECONDS)).isTrue(); return null; })
                .when(service).refresh(anyString());
        commit(() -> queue.request("refill"));
        assertThat(queue.confirmedAt("refill")).isNull();
        // 재계산을 요청하지 않은 확정은 남기지 않는다.
        commit(queue::confirmed);
        commit(() -> { queue.confirmed(); queue.request("a"); });
        var first = queue.confirmedAt("a");
        assertThat(first).isNotNull();
        commit(() -> { queue.confirmed(); queue.request("a"); });
        assertThat(queue.confirmedAt("a")).isEqualTo(first);

        queue.published("a",first-1);
        assertThat(registry.find(RecommendationMetrics.ACTION_PUBLICATION).timer()).isNull();
        queue.published("a",first);
        assertThat(registry.get(RecommendationMetrics.ACTION_PUBLICATION).timer().count()).isOne();
        assertThat(queue.confirmedAt("a")).isNull();
        release.countDown();
        finished();
    }
}

package com.yorijori.preference.service;

import com.yorijori.preference.config.RecommendationProperties;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.service.RecommendationFailure.Kind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.annotation.PreDestroy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@Slf4j
@EnableConfigurationProperties(RecommendationProperties.class)
class RecommendationQueue {
    private static final class Job {
        // 계산이 시작된 뒤 들어온 변경. 끝나면 최신 상태로 한 번 더 계산한다.
        private boolean changed;
        private int retries;
        private Future<?> waiting;
        private int ticket;
        // 아직 발행에 반영되지 않은 행동 가운데 가장 이른 확정 시각
        private Long confirmedAt;
    }

    private static final class Confirmed implements TransactionSynchronization {}

    private final HomeRepository home;
    private final ObjectProvider<HomeService> service;
    private final RecommendationProperties policy;
    private final RecommendationMetrics metrics;
    @Value("${preference.snapshot.enabled:false}")
    private boolean enabled;

    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256));
    // 재시도 대기만 맡는다. 계산은 항상 workers에서 한다.
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
    private final Map<String,Job> jobs = new HashMap<>();

    @Autowired
    RecommendationQueue(HomeRepository home, ObjectProvider<HomeService> service, RecommendationProperties policy,
                        RecommendationMetrics metrics) {
        this.home = home;
        this.service = service;
        this.policy = policy;
        this.metrics = metrics;
        timer.setRemoveOnCancelPolicy(true);
    }

    RecommendationQueue(HomeRepository home, ObjectProvider<HomeService> service) {
        this(home,service,RecommendationProperties.defaults(),new RecommendationMetrics(new SimpleMeterRegistry()));
    }

    void changed(String user, boolean safetyChanged) {
        if (enabled && home.invalidateTail(user,!safetyChanged)) request(user);
    }

    /** 현재 트랜잭션에서 행동이 확정됐음을 남긴다. 같은 트랜잭션이 재계산을 요청할 때만 시간을 잰다. */
    void confirmed() {
        if (enabled && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new Confirmed());
        }
    }

    void request(String user) {
        if (!enabled) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            private boolean confirmed;

            @Override public void beforeCommit(boolean readOnly) {
                confirmed = TransactionSynchronizationManager.getSynchronizations().stream().anyMatch(Confirmed.class::isInstance);
            }

            @Override public void afterCommit() { submit(user,confirmed ? System.nanoTime() : null); }
        });
    }

    void submit(String user) { submit(user,null); }

    // 같은 사용자는 한 번에 하나만 계산한다. 실행 중 쌓인 변경은 한 번의 최신 상태 조회로 합친다.
    private synchronized void submit(String user, Long confirmedAt) {
        var job = jobs.get(user);
        if (job==null) {
            jobs.put(user,job = new Job());
            job.confirmedAt = confirmedAt;
            execute(user,job);
            return;
        }
        if (job.confirmedAt==null) job.confirmedAt = confirmedAt;
        if (job.waiting==null) {
            job.changed = true;
            return;
        }
        // 새 변경은 이전 실패의 대기 시간과 남은 횟수를 물려받지 않는다.
        job.waiting.cancel(false);
        job.waiting = null;
        job.retries = 0;
        execute(user,job);
    }

    private void execute(String user, Job job) {
        try {
            workers.execute(() -> run(user,job));
        } catch (RejectedExecutionException full) {
            jobs.remove(user);
            metrics.rejected();
            log.warn("추천 계산 대기열 포화 또는 종료, 다음 조회에서 재검증");
        }
    }

    private void run(String user, Job job) {
        begin(job);
        Kind failure = Kind.PERMANENT;
        try {
            service.getObject().refresh(user);
            failure = null;
        } catch (RecommendationFailure known) {
            failure = known.kind();
            log.debug("추천 발행 보류 ({}, {})",failure,known.getCause()==null ? "-" : known.getCause().getClass().getSimpleName());
        } catch (RuntimeException defect) {
            log.warn("추천 재계산 오류 ({})",defect.getClass().getSimpleName());
        } finally {
            complete(user,job,failure);
        }
    }

    private synchronized void begin(Job job) {
        // 실행을 기다리는 동안 들어온 변경은 이번 조회에 포함된다.
        if (job.changed) job.retries = 0;
        job.changed = false;
    }

    private synchronized void complete(String user, Job job, Kind failure) {
        if (job.changed) {
            execute(user,job);
            return;
        }
        if (failure==null) {
            jobs.remove(user);
            return;
        }
        if (failure.retryable && job.retries<policy.retryDelays().size()) {
            var delay = policy.retryDelays().get(job.retries++);
            try {
                int ticket = ++job.ticket;
                job.waiting = timer.schedule(() -> retry(user,job,ticket),delay.toNanos(),TimeUnit.NANOSECONDS);
                metrics.retried(failure);
                return;
            } catch (RejectedExecutionException closing) {
                // 종료 중이면 아래에서 정리한다. 갱신 필요 상태는 DB에 남아 있다.
            }
        }
        jobs.remove(user);
        metrics.abandoned(failure);
        log.warn("추천 재계산 중단 reason={} retries={}, 기존 카드 유지, 다음 조회에서 재검증",failure,job.retries);
    }

    private synchronized void retry(String user, Job job, int ticket) {
        // 취소와 동시에 깨어난 이전 대기는 새 계산을 건드리지 않는다.
        if (job.waiting==null || job.ticket!=ticket || jobs.get(user)!=job) return;
        job.waiting = null;
        execute(user,job);
    }

    synchronized Long confirmedAt(String user) {
        var job = jobs.get(user);
        return job==null ? null : job.confirmedAt;
    }

    /** 발행 전에 읽은 확정 시각만 완료로 처리한다. 발행 중 새로 확정된 행동은 다음 발행에서 잰다. */
    void published(String user, Long confirmedAt) {
        if (confirmedAt==null) return;
        synchronized (this) {
            var job = jobs.get(user);
            if (job==null || !confirmedAt.equals(job.confirmedAt)) return;
            job.confirmedAt = null;
        }
        metrics.actionPublished(System.nanoTime()-confirmedAt);
    }

    synchronized boolean idle() {
        return jobs.isEmpty();
    }

    @PreDestroy
    void close() {
        timer.shutdownNow();
        workers.shutdownNow();
    }
}

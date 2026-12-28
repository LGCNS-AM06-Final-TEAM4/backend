package com.yorijori.preference.service;

import com.yorijori.preference.repository.HomeRepository;
import jakarta.annotation.PreDestroy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@Slf4j
@RequiredArgsConstructor
class RecommendationQueue {
    private final HomeRepository home;
    private final ObjectProvider<HomeService> service;
    @Value("${preference.snapshot.enabled:false}")
    private boolean enabled;

    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256));
    private final Map<String,Boolean> running = new HashMap<>();

    void changed(String user, boolean safetyChanged) {
        if (enabled && home.invalidateTail(user,!safetyChanged)) request(user);
    }

    void request(String user) {
        if (!enabled) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { submit(user); }
        });
    }

    // 같은 사용자는 한 번에 하나만 계산한다. 실행 중 쌓인 변경은 한 번의 최신 상태 조회로 합친다.
    synchronized void submit(String user) {
        if (running.containsKey(user)) {
            running.put(user,true);
            return;
        }
        running.put(user,false);
        try {
            workers.execute(() -> {
                try {
                    service.getObject().refresh(user);
                } catch (RuntimeException unavailable) {
                    log.debug("추천 발행 보류, 다음 조회에서 재검증 ({})",unavailable.getClass().getSimpleName());
                } finally {
                    complete(user);
                }
            });
        } catch (RejectedExecutionException full) {
            running.remove(user);
            log.warn("추천 계산 대기열 포화 또는 종료, 다음 조회에서 재검증");
        }
    }

    private synchronized void complete(String user) {
        if (Boolean.TRUE.equals(running.remove(user))) submit(user);
    }

    synchronized boolean idle() {
        return running.isEmpty();
    }

    @PreDestroy
    void close() { workers.shutdownNow(); }
}

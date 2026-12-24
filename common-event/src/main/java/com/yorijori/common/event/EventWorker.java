package com.yorijori.common.event;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 스레드 하나로 {@link #work}를 되풀이한다. 실패하면 잠시 쉬었다 다시 하고, 스레드가 죽는 일은 없게 한다. */
abstract class EventWorker {

    private static final int LOG_EVERY = 20;

    protected final Logger log = LoggerFactory.getLogger(getClass());
    private final String name;
    private final Duration retryDelay;
    private volatile Thread thread;

    EventWorker(String name, Duration retryDelay) {
        this.name = name;
        this.retryDelay = retryDelay;
    }

    /** 한 바퀴. 할 일이 없으면 안에서 잠시 기다린다. */
    abstract void work() throws InterruptedException;

    /** 시작할 때와 실패한 뒤에 되돌릴 상태가 있으면 되돌린다. */
    void reset() {
    }

    synchronized void start() {
        if (thread == null) {
            reset();
            thread = new Thread(this::run, name);
            thread.setDaemon(true);
            thread.start();
        }
    }

    /** 멈추라고 알리고 바로 돌아온다. 끝날 때까지 기다리려면 돌려받은 스레드를 join한다. 멈춰 있었으면 null. */
    synchronized Thread stop() {
        Thread stopping = thread;
        thread = null;
        if (stopping != null) {
            stopping.interrupt();
        }
        return stopping;
    }

    protected boolean active() {
        return thread == Thread.currentThread();
    }

    private void run() {
        int failures = 0;
        while (active()) {
            try {
                work();
                failures = 0;
            } catch (InterruptedException e) {
                return;
            } catch (Throwable e) { // Error로 스레드가 죽으면 서비스는 떠 있는데 이벤트만 멈춘다
                if (!active()) {
                    return;
                }
                if (failures++ % LOG_EVERY == 0) {
                    log.warn("{} 실패, {}ms마다 다시 시도: {}", name, retryDelay.toMillis(), Failures.summary(e));
                }
                reset();
                try {
                    Thread.sleep(retryDelay.toMillis());
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
        }
    }
}

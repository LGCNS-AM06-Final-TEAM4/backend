package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.yorijori.preference.repository.HomeRepository;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class RecommendationQueueTest {
    @Test
    @SuppressWarnings("unchecked")
    void burstsCoalescePerUserAndFailureDoesNotLoseLatestRequest() throws Exception {
        var service = mock(HomeService.class);
        ObjectProvider<HomeService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(service);
        var queue = new RecommendationQueue(mock(HomeRepository.class),provider);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var other = new CountDownLatch(1);
        var calls = new AtomicInteger();
        doAnswer(call -> {
            if (calls.incrementAndGet()==1) {
                started.countDown();
                release.await(5,TimeUnit.SECONDS);
                throw new IllegalStateException();
            }
            second.countDown();
            return null;
        }).when(service).refresh("a");
        doAnswer(call -> { other.countDown(); return null; }).when(service).refresh("b");
        try {
            queue.submit("a");
            assertThat(started.await(5,TimeUnit.SECONDS)).isTrue();
            for (int i=0;i<100;i++) queue.submit("a");
            queue.submit("b");
            assertThat(other.await(5,TimeUnit.SECONDS)).isTrue();
            assertThat(calls.get()).isOne();
            release.countDown();
            assertThat(second.await(5,TimeUnit.SECONDS)).isTrue();
            assertThat(calls.get()).isEqualTo(2);
        } finally {
            release.countDown();
            queue.close();
        }
    }
}

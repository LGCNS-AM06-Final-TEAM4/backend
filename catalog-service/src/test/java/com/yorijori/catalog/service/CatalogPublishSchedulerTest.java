package com.yorijori.catalog.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

class CatalogPublishSchedulerTest {
    private final ProductChangePublisher changes = mock(ProductChangePublisher.class);
    private final RecommendationPublisher recommendations = mock(RecommendationPublisher.class);

    private CatalogPublishScheduler scheduler(boolean changesEnabled, boolean recommendationsEnabled) {
        return new CatalogPublishScheduler(changes, recommendations, changesEnabled, recommendationsEnabled);
    }

    @Test
    void releaseIsPublishedAfterProductRevisionsAreRaised() {
        when(changes.publish()).thenReturn(true);
        scheduler(true, true).publish();

        var order = inOrder(changes, recommendations);
        order.verify(changes).publish();
        order.verify(recommendations).publish();
    }

    @Test
    void releaseWaitsWhenRevisionsWereNotChecked() {
        when(changes.publish()).thenReturn(false); // 다른 서버가 확인하는 중이고, 그 서버가 이어서 발행한다
        scheduler(true, true).publish();
        verifyNoInteractions(recommendations);
    }

    @Test
    void releaseWaitsWhenRaisingRevisionsFails() {
        when(changes.publish()).thenThrow(new IllegalArgumentException("실패"));
        assertThatThrownBy(() -> scheduler(true, true).publish()).hasMessage("실패");
        verifyNoInteractions(recommendations);
    }

    @Test
    void dataNotReadyForAReleaseIsOnlyLogged() {
        when(changes.publish()).thenReturn(true);
        doThrow(new IllegalStateException("상품이 없습니다")).when(recommendations).publish();
        assertThatCode(() -> scheduler(true, true).publish()).doesNotThrowAnyException();
    }

    @Test
    void eachJobCanBeTurnedOffSeparately() {
        scheduler(false, true).publish();
        verifyNoInteractions(changes);
        verify(recommendations).publish();

        clearInvocations(recommendations);
        scheduler(true, false).publish();
        verify(changes).publish();
        verifyNoInteractions(recommendations);
    }
}

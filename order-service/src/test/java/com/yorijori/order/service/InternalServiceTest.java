package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.Ids;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.dto.InternalDto;
import com.yorijori.order.repository.CartRepository;
import com.yorijori.order.repository.InternalRepository;
import com.yorijori.order.repository.SavedCombinationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** API-ORD-I01 담은 수·현재 수 (팀 명세: 일반 상품 행·조합 묶음 각 1개, ORD-005와 같은 기준). */
class InternalServiceTest {

    private static final String USER = "user_1";
    private static final String CART = Ids.cartId(USER);

    private InternalRepository repository;
    private CartRepository cart;
    private InternalService service;

    @BeforeEach
    void setUp() {
        repository = mock(InternalRepository.class);
        cart = mock(CartRepository.class);
        service = new InternalService(repository, cart, mock(SavedCombinationRepository.class));
    }

    @Test
    void 현재_수는_배지와_같은_묶음_수이고_상품_줄_수가_아니다() {
        when(repository.countAddedSince(eq(CART), any())).thenReturn(1);
        when(cart.countEntries(CART)).thenReturn(3);
        when(cart.countLines(CART)).thenReturn(7);

        InternalDto.CartAdditionCount res = service.cartAdditions(USER, "2026-12-17T15:00:00Z");

        assertThat(res.addedCount()).isEqualTo(1);
        assertThat(res.currentCount()).isEqualTo(3);
        verify(cart, never()).countLines(CART);
    }

    @Test
    void since의_더하기가_공백으로_와도_같은_시각으로_읽는다() {
        service.cartAdditions(USER, "2026-12-18T00:00:00 09:00");

        verify(repository).countAddedSince(CART, OffsetDateTime.of(2026, 12, 18, 0, 0, 0, 0, ZoneOffset.ofHours(9)));
    }

    @Test
    void since가_없으면_400_VALIDATION_ERROR() {
        assertThatThrownBy(() -> service.cartAdditions(USER, " "))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.VALIDATION_ERROR);
    }
}

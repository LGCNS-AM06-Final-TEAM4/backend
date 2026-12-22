package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.Ids;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.dto.InternalDto;
import com.yorijori.order.repository.CartRepository;
import com.yorijori.order.repository.InternalRepository;
import com.yorijori.order.repository.SavedCombinationRepository;
import com.yorijori.order.repository.WithdrawalRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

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
    private WithdrawalRepository withdrawal;
    private InternalService service;

    @BeforeEach
    void setUp() {
        repository = mock(InternalRepository.class);
        cart = mock(CartRepository.class);
        withdrawal = mock(WithdrawalRepository.class);
        service = new InternalService(repository, cart, mock(SavedCombinationRepository.class), withdrawal);
    }

    // ---------------------------------------------------------------- 탈퇴 사용자 (EVT-001, 공통 규격 삭제 처리)

    @Test
    void 탈퇴한_사용자의_I01은_0_0() {
        when(withdrawal.isWithdrawn(USER)).thenReturn(true);
        when(cart.countEntries(CART)).thenReturn(3);

        InternalDto.CartAdditionCount res = service.cartAdditions(USER, "2026-12-17T15:00:00Z");

        assertThat(res.addedCount()).isZero();
        assertThat(res.currentCount()).isZero();
    }

    @Test
    void 탈퇴한_사용자의_I02는_빈_목록() {
        when(withdrawal.isWithdrawn(USER)).thenReturn(true);

        assertThat(service.purchasedCombinations(USER, null, null).items()).isEmpty();
        verify(repository, never()).findPurchased(any(), any(), any());
    }

    @Test
    void 탈퇴한_사용자의_I03은_모두_산_적_없음() {
        when(withdrawal.isWithdrawn(USER)).thenReturn(true);

        InternalDto.PurchasedProducts res = service.purchasedProducts(USER,
                new InternalDto.PurchasedProductsRequest(List.of("p1", "p2")));

        assertThat(res.items()).allMatch(p -> !p.purchased() && p.lastPurchasedAt() == null);
        verify(repository, never()).findLastPurchases(any(), any());
    }

    @Test
    void 탈퇴한_사용자의_I05는_404() {
        when(withdrawal.isWithdrawn(USER)).thenReturn(true);

        assertThatThrownBy(() -> service.myCombinationState(USER, "c1"))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.MY_COMBINATION_NOT_FOUND);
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

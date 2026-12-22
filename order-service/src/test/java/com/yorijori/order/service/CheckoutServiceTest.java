package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.client.CatalogClient;
import com.yorijori.order.client.CombinationClient;
import com.yorijori.order.client.CommunityClient;
import com.yorijori.order.client.ProductInfo;
import com.yorijori.order.domain.Ids;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.dto.CartDto;
import com.yorijori.order.dto.OrderDto;
import com.yorijori.order.repository.CartRepository;
import com.yorijori.order.repository.CommandReceiptRepository;
import com.yorijori.order.repository.OrderRepository;
import com.yorijori.order.repository.OutboxRepository;
import com.yorijori.order.repository.SavedCombinationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 결제 ORD-011 (팀 명세): 한 트랜잭션 저장, 같은 키 재요청, 결제 중 변경, 일부 품절, 판매가 미확인. */
class CheckoutServiceTest {

    private static final String USER = "user_1";
    private static final String CART = Ids.cartId(USER);
    private static final String KEY = "0193f2a4-5b6c-7d8e-9f01-23456789abcd";

    private CartRepository carts;
    private CartSelection selection;
    private OrderRepository orders;
    private CommandReceiptRepository receipts;
    private OutboxRepository outbox;
    private CatalogClient catalog;
    private TransactionTemplate tx;
    private CheckoutService service;

    private final CartRepository.EntryRow entry =
            new CartRepository.EntryRow("e1", "PRODUCT", null, null, null, true);
    private final CartRepository.ItemRow itemA =
            new CartRepository.ItemRow("ci1", "e1", "PRODUCT", "pA", "pA", 2, null, null);
    private final CartRepository.ItemRow itemB =
            new CartRepository.ItemRow("ci2", "e1", "PRODUCT", "pB", "pB", 1, null, null);

    @BeforeEach
    void setUp() {
        carts = mock(CartRepository.class);
        selection = mock(CartSelection.class);
        orders = mock(OrderRepository.class);
        receipts = mock(CommandReceiptRepository.class);
        outbox = mock(OutboxRepository.class);
        catalog = mock(CatalogClient.class);
        tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        service = new CheckoutService(carts, selection, orders, mock(SavedCombinationRepository.class), receipts,
                outbox, catalog, mock(CombinationClient.class), mock(CommunityClient.class), tx,
                JsonMapper.builder().build());

        when(receipts.find(USER, KEY)).thenReturn(Optional.empty());
        when(orders.findByCommand(USER, KEY)).thenReturn(Optional.empty());
        when(selection.resolve(eq(CART), any(), any()))
                .thenReturn(new CartSelection.Selected(List.of("e1"), List.of(itemA, itemB), List.of(entry)));
        when(carts.findItems(CART)).thenReturn(List.of(itemA, itemB)); // 결제 중 변경 없음
    }

    /** salePrice=판매가(discountPrice). 정가(price)는 늘 있게 두어, 판매가가 없을 때 정가로 결제하지 않는지 본다. */
    private static ProductInfo product(String id, Integer salePrice, Boolean soldOut) {
        int listPrice = salePrice == null ? 9_000 : salePrice + 500;
        return new ProductInfo(id, null, null, "상품 " + id, null, List.of(), listPrice, salePrice, null, soldOut, 1L,
                "v1");
    }

    private static CartDto.SelectionRequest request() {
        return new CartDto.SelectionRequest(List.of("ci1", "ci2"), List.of());
    }

    @Test
    void 일부_품절이면_빼고_한_트랜잭션에_저장한다() {
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false),
                "pB", product("pB", 5000, true)));

        OrderDto.CheckoutResponse res = service.checkoutCart(USER, KEY, request());

        assertThat(res.paidAmount()).isEqualTo(2000);
        assertThat(res.paidItemCount()).isEqualTo(1);
        assertThat(res.excludedItems()).extracting(OrderDto.ExcludedItem::productId, OrderDto.ExcludedItem::reasonCode)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("pB", "SOLD_OUT"));
        assertThat(res.orderedAt()).endsWith("Z");
        // 준비 1번 + 저장 1번. 저장은 한 트랜잭션 안에서 PAID·영수증·이벤트·장바구니 정리까지 끝낸다
        verify(tx, times(2)).execute(any());
        verify(orders).markPaid(eq(res.orderId()), eq(2000L), any());
        verify(receipts).insert(eq(USER), eq(KEY), eq(CheckoutService.COMMAND_CHECKOUT_CART), anyString(), anyString());
        verify(outbox).orderPaid(eq(res.orderId()), eq(USER), any(), eq(List.of()));
        verify(carts).deleteEntries(List.of("e1"));
    }

    @Test
    void 판매가를_모르면_503_CHECKOUT_NOT_READY이고_주문을_만들지_않는다() {
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false),
                "pB", product("pB", null, false)));

        assertThatThrownBy(() -> service.checkoutCart(USER, KEY, request()))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.CHECKOUT_NOT_READY);
        verify(orders, never()).insertPendingOrder(anyString(), anyString(), anyString(), anyString(), anyString(), any());
        verify(receipts, never()).insert(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void 품절이면서_판매가도_없는_상품은_결제를_막지_않고_SOLD_OUT으로_뺀다() {
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false),
                "pB", product("pB", null, true)));

        OrderDto.CheckoutResponse res = service.checkoutCart(USER, KEY, request());

        assertThat(res.paidAmount()).isEqualTo(2000);
        assertThat(res.excludedItems()).extracting(OrderDto.ExcludedItem::productId, OrderDto.ExcludedItem::reasonCode)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("pB", "SOLD_OUT"));
        verify(orders).markPaid(eq(res.orderId()), eq(2000L), any());
    }

    @Test
    void 판매_상태를_모르면_판매가가_있어도_503() {
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false),
                "pB", product("pB", 5000, null)));

        assertThatThrownBy(() -> service.checkoutCart(USER, KEY, request()))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.CHECKOUT_NOT_READY);
    }

    @Test
    void 저장_중_DB_오류는_503_CHECKOUT_NOT_READY이고_영수증을_남기지_않아_같은_키로_재시도할_수_있다() {
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false),
                "pB", product("pB", 5000, false)));
        // 첫 시도는 DB 끊김, 두 번째는 정상
        doThrow(new DataAccessResourceFailureException("connection reset")).doNothing()
                .when(orders).insertGroup(anyString(), anyString(), anyString(), any(), any(), any(), any(), any());

        assertThatThrownBy(() -> service.checkoutCart(USER, KEY, request()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.CHECKOUT_NOT_READY);
        verify(receipts, never()).insert(anyString(), anyString(), anyString(), anyString(), anyString());
        verify(orders, never()).markPaid(anyString(), anyLong(), any());

        // DB가 돌아온 뒤 같은 키로 다시 보내면 결제된다 (실패가 영수증에 남지 않음)
        OrderDto.CheckoutResponse res = service.checkoutCart(USER, KEY, request());
        assertThat(res.paidAmount()).isEqualTo(7000);
    }

    @Test
    void 결제_중_고른_묶음이_바뀌면_409_CART_CHANGED이고_아무것도_남기지_않는다() {
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false),
                "pB", product("pB", 5000, false)));
        CartRepository.ItemRow changedA = new CartRepository.ItemRow("ci1", "e1", "PRODUCT", "pA", "pA", 3, null, null);
        when(carts.findItems(CART)).thenReturn(List.of(changedA, itemB));

        assertThatThrownBy(() -> service.checkoutCart(USER, KEY, request()))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.CART_CHANGED);
        verify(orders, never()).insertPendingOrder(anyString(), anyString(), anyString(), anyString(), anyString(), any());
        verify(receipts, never()).insert(anyString(), anyString(), anyString(), anyString(), anyString());
        verify(orders, never()).markPaid(anyString(), anyLong(), any());
    }

    @Test
    void 같은_키_같은_본문은_처음_응답을_그대로_돌려준다() {
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false),
                "pB", product("pB", 5000, false)));
        OrderDto.CheckoutResponse first = service.checkoutCart(USER, KEY, request());

        ArgumentCaptor<String> hash = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(receipts).insert(eq(USER), eq(KEY), eq(CheckoutService.COMMAND_CHECKOUT_CART), hash.capture(), body.capture());
        when(receipts.find(USER, KEY)).thenReturn(Optional.of(
                new CommandReceiptRepository.Receipt(CheckoutService.COMMAND_CHECKOUT_CART, hash.getValue(), body.getValue())));

        OrderDto.CheckoutResponse again = service.checkoutCart(USER, KEY, request());

        assertThat(again).isEqualTo(first);
        verify(catalog, times(1)).findMany(anyCollection()); // 다시 계산하지 않는다
        verify(orders, times(1)).insertPendingOrder(anyString(), anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void 같은_키에_다른_본문은_422_COMMAND_PAYLOAD_MISMATCH() {
        when(receipts.find(USER, KEY)).thenReturn(Optional.of(
                new CommandReceiptRepository.Receipt(CheckoutService.COMMAND_CHECKOUT_CART, "other-hash", "{}")));

        assertThatThrownBy(() -> service.checkoutCart(USER, KEY, request()))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.COMMAND_PAYLOAD_MISMATCH);
        verify(catalog, never()).findMany(anyCollection());
    }

    @Test
    void 모두_품절이면_409_NOTHING_PAYABLE() {
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, true),
                "pB", product("pB", 5000, true)));

        assertThatThrownBy(() -> service.checkoutCart(USER, KEY, request()))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.NOTHING_PAYABLE);
        verify(orders, never()).insertStockRequest(anyString(), anyString(), anyString(), anyInt());
    }
}

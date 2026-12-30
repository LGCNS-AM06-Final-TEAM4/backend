package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.client.CatalogClient;
import com.yorijori.order.client.CombinationClient;
import com.yorijori.order.client.Composition;
import com.yorijori.order.client.CommunityClient;
import com.yorijori.order.client.InventoryClient;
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
import org.mockito.InOrder;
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
import static org.mockito.Mockito.inOrder;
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
    private SavedCombinationRepository saved;
    private CombinationClient combinations;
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
        saved = mock(SavedCombinationRepository.class);
        combinations = mock(CombinationClient.class);
        service = new CheckoutService(carts, selection, orders, saved, receipts,
                outbox, catalog, combinations, mock(CommunityClient.class), tx,
                JsonMapper.builder().build(), Optional.empty());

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
    void 피드_조합을_결제하면_COM_I01_인원을_구매_조합에_남긴다() {
        CommunityClient community = mock(CommunityClient.class);
        CheckoutService feedService = new CheckoutService(carts, selection, orders,
                mock(SavedCombinationRepository.class), receipts, outbox, catalog, mock(CombinationClient.class),
                community, tx, JsonMapper.builder().build(), Optional.empty());
        CartRepository.EntryRow feedEntry = new CartRepository.EntryRow("e2", "FEED", null, "feed_1", "캠핑 피드", true);
        CartRepository.ItemRow feedItem = new CartRepository.ItemRow("ci3", "e2", "FEED", "pA", "pA", 2, null, null);
        when(selection.resolve(eq(CART), any(), any()))
                .thenReturn(new CartSelection.Selected(List.of("e2"), List.of(feedItem), List.of(feedEntry)));
        when(carts.findItems(CART)).thenReturn(List.of(feedItem));
        when(catalog.findMany(anyCollection())).thenReturn(Map.of("pA", product("pA", 1000, false)));
        when(community.getFeedComposition("feed_1")).thenReturn(new com.yorijori.order.client.Composition(
                "캠핑 피드", "https://img/feed.jpg", "작성자", 0, null, null, null, 4, List.of()));

        feedService.checkoutCart(USER, KEY, new CartDto.SelectionRequest(List.of("ci3"), List.of()));

        verify(orders).insertPurchasedCombination(anyString(), anyString(), eq(USER), eq("캠핑 피드"), eq(4),
                eq("https://img/feed.jpg"), any(), any());
    }

    /** 사진이 있는 상품. salePrice=판매가. */
    private static ProductInfo productWithImage(String id, int salePrice, String imageUrl) {
        return new ProductInfo(id, null, null, "상품 " + id, null, imageUrl == null ? List.of() : List.of(imageUrl),
                salePrice + 500, salePrice, null, false, 1L, "v1");
    }

    /** 조합 사진이 없을 때 결제한 조합의 대표 사진을 고른다 (WBS 2.6.10). 구성 줄 순서는 [사이드1, 메인3]. */
    private void checkoutFeedWithoutPhoto(String sideImage, String mainImage) {
        CommunityClient community = mock(CommunityClient.class);
        CheckoutService feedService = new CheckoutService(carts, selection, orders,
                mock(SavedCombinationRepository.class), receipts, outbox, catalog, mock(CombinationClient.class),
                community, tx, JsonMapper.builder().build(), Optional.empty());
        CartRepository.EntryRow feedEntry = new CartRepository.EntryRow("e2", "FEED", null, "feed_1", "캠핑 피드", true);
        CartRepository.ItemRow side = new CartRepository.ItemRow("ci3", "e2", "FEED", "pS", "pS", 1, "SIDE", null);
        CartRepository.ItemRow main = new CartRepository.ItemRow("ci4", "e2", "FEED", "pM", "pM", 1, "MAIN", null);
        when(selection.resolve(eq(CART), any(), any()))
                .thenReturn(new CartSelection.Selected(List.of("e2"), List.of(side, main), List.of(feedEntry)));
        when(carts.findItems(CART)).thenReturn(List.of(side, main));
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pS", productWithImage("pS", 1000, sideImage),
                "pM", productWithImage("pM", 2000, mainImage)));
        when(community.getFeedComposition("feed_1")).thenReturn(new com.yorijori.order.client.Composition(
                "캠핑 피드", null, "작성자", 0, null, null, null, 4, List.of()));

        feedService.checkoutCart(USER, KEY, new CartDto.SelectionRequest(List.of("ci3", "ci4"), List.of()));
    }

    @Test
    void 조합_사진이_없으면_첫_줄이_사이드여도_메인_상품_사진을_대표로_남긴다() {
        checkoutFeedWithoutPhoto("https://img/side1.jpg", "https://img/main3.jpg");

        verify(orders).insertPurchasedCombination(anyString(), anyString(), eq(USER), eq("캠핑 피드"), eq(4),
                eq("https://img/main3.jpg"), any(), any());
    }

    @Test
    void 메인_상품_사진이_없으면_사이드_사진을_대표로_남긴다() {
        checkoutFeedWithoutPhoto("https://img/side1.jpg", null);

        verify(orders).insertPurchasedCombination(anyString(), anyString(), eq(USER), eq("캠핑 피드"), eq(4),
                eq("https://img/side1.jpg"), any(), any());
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

    @Test
    void 공개_결제는_재고를_바꾸지_않고_NOT_APPLIED로_남긴다() {
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false),
                "pB", product("pB", 5000, false)));

        OrderDto.CheckoutResponse res = service.checkoutCart(USER, KEY, request());

        verify(orders).updateStockStatus(res.orderId(), "NOT_APPLIED", null);
        verify(orders, never()).updateStockStep(anyString(), anyString(), anyString(), any());
    }

    // ------------------------------------------------------------------ 재고 검증 모드 (inventory-test, WBS 2.6.6.3)

    private InventoryClient stock;
    private CheckoutService stockService;

    /** 재고 검증 모드: SKU pA 2개만 고른 장바구니. */
    private void stockMode() {
        stock = mock(InventoryClient.class);
        stockService = new CheckoutService(carts, selection, orders, mock(SavedCombinationRepository.class), receipts,
                outbox, catalog, mock(CombinationClient.class), mock(CommunityClient.class), tx,
                JsonMapper.builder().build(), Optional.of(stock));
        when(selection.resolve(eq(CART), any(), any()))
                .thenReturn(new CartSelection.Selected(List.of("e1"), List.of(itemA), List.of(entry)));
        when(carts.findItems(CART)).thenReturn(List.of(itemA));
        when(catalog.findMany(anyCollection())).thenReturn(Map.of("pA", product("pA", 1000, false)));
    }

    private static CartDto.SelectionRequest onlyA() {
        return new CartDto.SelectionRequest(List.of("ci1"), List.of());
    }

    private void reserveReturns(String status, int available, long version) {
        when(stock.send(anyString(), anyString(), eq(InventoryClient.Operation.RESERVE), eq("pA"), eq(2)))
                .thenReturn(new InventoryClient.Result(status, available, version));
    }

    @org.junit.jupiter.api.AfterEach
    void clearRequest() {
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void 재고모드_예약_확정을_확인한_뒤에만_주문을_PAID로_기록한다() {
        stockMode();
        reserveReturns("RESERVED", 3, 1);
        when(stock.send(anyString(), anyString(), eq(InventoryClient.Operation.COMMIT), eq("pA"), eq(2)))
                .thenReturn(new InventoryClient.Result("COMMITTED", 3, 2));

        OrderDto.CheckoutResponse res = stockService.checkoutCart(USER, KEY, onlyA());

        String orderId = res.orderId();
        ArgumentCaptor<String> commandIds = ArgumentCaptor.forClass(String.class);
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(orders, stock);
        order.verify(orders).insertPendingOrder(eq(orderId), eq(USER), eq(KEY), anyString(), eq("CART"), any());
        order.verify(orders).insertStockRequest(eq("pA"), eq(orderId), commandIds.capture(), eq(2));
        String reserveId = commandIds.getValue();
        order.verify(orders).updateStockStep(orderId, reserveId, "RESERVE_REQUESTED", null); // 호출 전에 저장
        order.verify(stock).send(reserveId, orderId, InventoryClient.Operation.RESERVE, "pA", 2);
        order.verify(orders).updateStockStep(orderId, reserveId, "RESERVED", 1L);
        order.verify(orders).updateStockStep(eq(orderId), commandIds.capture(), eq("COMMIT_REQUESTED"), eq(null));
        String commitId = commandIds.getValue();
        order.verify(stock).send(commitId, orderId, InventoryClient.Operation.COMMIT, "pA", 2);
        order.verify(orders).updateStockStep(orderId, commitId, "COMMITTED", 2L);
        order.verify(orders).markPaid(eq(orderId), eq(2000L), any());

        assertThat(commitId).isNotEqualTo(reserveId); // 단계마다 새 명령 ID
        verify(orders, never()).updateStockStatus(anyString(), eq("NOT_APPLIED"), any());
        verify(orders, never()).markFailed(anyString());
        verify(stock, never()).send(anyString(), anyString(), eq(InventoryClient.Operation.RELEASE), anyString(), anyInt());
        verify(receipts).insert(eq(USER), eq(KEY), eq(CheckoutService.COMMAND_CHECKOUT_CART), anyString(), anyString());
        verify(outbox).orderPaid(eq(orderId), eq(USER), any(), eq(List.of()));
    }

    @Test
    void 재고모드_재고가_부족하면_409이고_해제_없이_주문을_실패로_남긴다() {
        stockMode();
        reserveReturns("INSUFFICIENT", 1, 7);

        assertThatThrownBy(() -> stockService.checkoutCart(USER, KEY, onlyA()))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.INSUFFICIENT_STOCK);

        verify(orders).updateStockStatus(anyString(), eq("INSUFFICIENT"), eq(7L));
        verify(orders).markFailed(anyString());
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(receipts).insert(eq(USER), eq(KEY), eq(CheckoutService.COMMAND_CHECKOUT_CART), anyString(), body.capture());
        assertThat(body.getValue()).contains("\"code\":\"INSUFFICIENT_STOCK\""); // 같은 키 재요청에 같은 오류
        verify(stock, times(1)).send(anyString(), anyString(), any(), anyString(), anyInt()); // 확정·해제 없음
        verify(orders, never()).markPaid(anyString(), anyLong(), any());
        verify(outbox, never()).orderPaid(anyString(), anyString(), any(), any());
    }

    @Test
    void 재고모드_모의_결제가_실패하면_예약한_수량을_전부_해제하고_402() {
        stockMode();
        reserveReturns("RESERVED", 3, 1);
        when(stock.send(anyString(), anyString(), eq(InventoryClient.Operation.RELEASE), eq("pA"), eq(2)))
                .thenReturn(new InventoryClient.Result("RELEASED", 5, 2));
        org.springframework.mock.web.MockHttpServletRequest http = new org.springframework.mock.web.MockHttpServletRequest();
        http.addHeader(CheckoutService.MOCK_PAYMENT_HEADER, "FAIL");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(http));

        assertThatThrownBy(() -> stockService.checkoutCart(USER, KEY, onlyA()))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.PAYMENT_FAILED);

        ArgumentCaptor<String> releaseId = ArgumentCaptor.forClass(String.class);
        verify(orders).updateStockStep(anyString(), releaseId.capture(), eq("RELEASE_REQUESTED"), eq(null));
        verify(stock).send(eq(releaseId.getValue()), anyString(), eq(InventoryClient.Operation.RELEASE), eq("pA"), eq(2));
        verify(orders).updateStockStatus(anyString(), eq("RELEASED"), eq(2L));
        verify(orders).markFailed(anyString());
        verify(stock, never()).send(anyString(), anyString(), eq(InventoryClient.Operation.COMMIT), anyString(), anyInt());
        verify(orders, never()).markPaid(anyString(), anyLong(), any());
    }

    @Test
    void 재고모드_확정_결과를_모르면_해제하지_않고_PENDING으로_두고_503() {
        stockMode();
        reserveReturns("RESERVED", 3, 1);
        when(stock.send(anyString(), anyString(), eq(InventoryClient.Operation.COMMIT), eq("pA"), eq(2)))
                .thenThrow(new InventoryClient.Unknown("timeout", null));

        assertThatThrownBy(() -> stockService.checkoutCart(USER, KEY, onlyA()))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.CHECKOUT_NOT_READY);

        verify(stock, never()).send(anyString(), anyString(), eq(InventoryClient.Operation.RELEASE), anyString(), anyInt());
        verify(orders, never()).markFailed(anyString());
        verify(orders, never()).markPaid(anyString(), anyLong(), any());
        verify(receipts, never()).insert(anyString(), anyString(), anyString(), anyString(), anyString());
        verify(orders, never()).updateStockStep(anyString(), anyString(), eq("COMMITTED"), any());
    }

    @Test
    void 재고모드_예약이_거절되면_재고는_그대로라_주문만_실패로_남긴다() {
        stockMode();
        when(stock.send(anyString(), anyString(), eq(InventoryClient.Operation.RESERVE), eq("pA"), eq(2)))
                .thenThrow(new InventoryClient.Rejected(404, "SKU_NOT_FOUND"));

        assertThatThrownBy(() -> stockService.checkoutCart(USER, KEY, onlyA()))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.PRODUCT_NOT_FOUND);

        verify(orders).updateStockStatus(anyString(), eq("FAILED"), eq(null));
        verify(orders).markFailed(anyString());
        verify(stock, times(1)).send(anyString(), anyString(), any(), anyString(), anyInt());
    }

    @Test
    void 재고모드는_SKU_2종_주문을_400으로_막고_아무것도_남기지_않는다() {
        stockMode();
        when(selection.resolve(eq(CART), any(), any()))
                .thenReturn(new CartSelection.Selected(List.of("e1"), List.of(itemA, itemB), List.of(entry)));
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false),
                "pB", product("pB", 5000, false)));

        assertThatThrownBy(() -> stockService.checkoutCart(USER, KEY, request()))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.VALIDATION_ERROR);

        verify(stock, never()).send(anyString(), anyString(), any(), anyString(), anyInt());
        verify(orders, never()).insertPendingOrder(anyString(), anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void 재고모드_계산하는_사이_같은_키가_끝났으면_SKU_수와_상관없이_처음_응답을_준다() {
        // 처음 요청(같은 본문)이 남긴 영수증을 만든다
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false),
                "pB", product("pB", 5000, false)));
        OrderDto.CheckoutResponse first = service.checkoutCart(USER, KEY, request());
        ArgumentCaptor<String> hash = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(receipts).insert(eq(USER), eq(KEY), eq(CheckoutService.COMMAND_CHECKOUT_CART), hash.capture(), body.capture());

        // 재고 모드: 준비 단계에서는 영수증이 없고(아직 처리 중), 계산하는 사이 끝나 payWithStock 잠금 안에서 보인다
        stockMode();
        when(selection.resolve(eq(CART), any(), any()))
                .thenReturn(new CartSelection.Selected(List.of("e1"), List.of(itemA, itemB), List.of(entry)));
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false),
                "pB", product("pB", 5000, false)));
        when(receipts.find(USER, KEY)).thenReturn(Optional.empty(), Optional.of(
                new CommandReceiptRepository.Receipt(CheckoutService.COMMAND_CHECKOUT_CART, hash.getValue(), body.getValue())));

        OrderDto.CheckoutResponse again = stockService.checkoutCart(USER, KEY, request());

        assertThat(again).isEqualTo(first); // SKU 2종이어도 400이 아니라 처음 응답
        verify(stock, never()).send(anyString(), anyString(), any(), anyString(), anyInt());
        verify(orders, times(1)).insertPendingOrder(anyString(), anyString(), anyString(), anyString(), anyString(), any());
    }

    // ---------------------------------------------------------------- 결제한 AI 조합은 임시 저장에서 뺀다

    @Test
    void 바로_구매한_AI_조합은_임시_저장에서_뺀다() {
        when(combinations.getSnapshot("cmb_1", USER)).thenReturn(new Composition("캠핑 삼겹살", null, null, 0, 1,
                "camping", null, 4, List.of(new Composition.Item("pA", null, 1, "MAIN"))));
        when(catalog.findMany(anyCollection())).thenReturn(Map.of("pA", product("pA", 1000, false)));

        service.checkoutDirect(USER, KEY, new OrderDto.DirectCheckoutRequest("cmb_1", null));

        // 저장 조합 잠금 → 장바구니 잠금 (탈퇴 처리와 같은 순서) 안에서 정리한다
        InOrder order = inOrder(saved, carts, orders);
        order.verify(saved).lockUser(USER);
        order.verify(carts).lockCart(CART, USER);
        order.verify(orders).markPaid(anyString(), eq(1000L), any());
        order.verify(saved).markPurchasedDraftsDeleted(USER, List.of("cmb_1"));
    }

    @Test
    void 장바구니로_결제한_AI_조합만_임시_저장에서_빼고_저장한_조합은_건드리지_않는다() {
        CartRepository.EntryRow ai = new CartRepository.EntryRow("e2", "AI_COMBINATION", "cmb_2", null, "혼밥", true);
        CartRepository.EntryRow mine = new CartRepository.EntryRow("e3", "SAVED_COMBINATION", "sc_1", null, "저장", true);
        CartRepository.ItemRow aiItem = new CartRepository.ItemRow("ci3", "e2", "AI_COMBINATION", "pA", "pA", 1, "MAIN", null);
        CartRepository.ItemRow mineItem = new CartRepository.ItemRow("ci4", "e3", "SAVED_COMBINATION", "pB", "pB", 1, "MAIN", null);
        when(selection.resolve(eq(CART), any(), any()))
                .thenReturn(new CartSelection.Selected(List.of("e2", "e3"), List.of(aiItem, mineItem), List.of(ai, mine)));
        when(carts.findItems(CART)).thenReturn(List.of(aiItem, mineItem));
        when(combinations.getSnapshot("cmb_2", USER)).thenThrow(new BusinessException(OrderErrorCode.SERVICE_UNAVAILABLE));
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false), "pB", product("pB", 2000, false)));

        service.checkoutCart(USER, KEY, new CartDto.SelectionRequest(List.of(), List.of("e2", "e3")));

        verify(saved).markPurchasedDraftsDeleted(USER, List.of("cmb_2")); // sc_1(저장한 조합)은 넘기지 않는다
    }

    @Test
    void 일반_상품만_결제하면_정리할_임시_저장이_없다() {
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "pA", product("pA", 1000, false), "pB", product("pB", 5000, false)));

        service.checkoutCart(USER, KEY, request());

        verify(saved).markPurchasedDraftsDeleted(USER, List.of());
    }
}

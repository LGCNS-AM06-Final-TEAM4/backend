package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.client.CatalogClient;
import com.yorijori.order.client.CombinationClient;
import com.yorijori.order.client.CommunityClient;
import com.yorijori.order.client.ProductInfo;
import com.yorijori.order.domain.Ids;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.dto.AddCartItemRequest;
import com.yorijori.order.dto.AddCartItemResponse;
import com.yorijori.order.dto.CartDto;
import com.yorijori.order.repository.CartRepository;
import com.yorijori.order.repository.OrderRepository;
import com.yorijori.order.repository.OutboxRepository;
import com.yorijori.order.repository.ProductSnapshotRepository;
import com.yorijori.order.repository.PurchasedCombinationRepository;
import com.yorijori.order.repository.SavedCombinationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 장바구니 담기·다시 담기·개수 (팀 명세 ORD-001·003·005). DB는 mock이고 SQL은 따로 PostgreSQL에서 확인했다. */
class CartServiceTest {

    private static final String USER = "user_1";
    private static final String CART = Ids.cartId(USER);

    private CatalogClient catalog;
    private CartRepository repository;
    private OrderRepository orders;
    private PurchasedCombinationRepository purchased;
    private OutboxRepository outbox;
    private CartService service;

    @BeforeEach
    void setUp() {
        catalog = mock(CatalogClient.class);
        repository = mock(CartRepository.class);
        orders = mock(OrderRepository.class);
        purchased = mock(PurchasedCombinationRepository.class);
        outbox = mock(OutboxRepository.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        service = new CartService(catalog, mock(CombinationClient.class), mock(CommunityClient.class), repository,
                mock(ProductSnapshotRepository.class), mock(SavedCombinationRepository.class), purchased, orders,
                outbox, mock(ProductLookup.class), mock(CartSelection.class), tx,
                mock(PlatformTransactionManager.class));
    }

    private static ProductInfo product(String id, Integer price, Integer discount, Boolean soldOut) {
        return new ProductInfo(id, null, null, "상품 " + id, null, List.of(), price, discount, null, soldOut, 1L, "v1");
    }

    // ---------------------------------------------------------------- ORD-001 옵션별 담기

    @Test
    void 같은_상품의_다른_옵션은_새_줄로_담는다() {
        when(catalog.findOne("p1")).thenReturn(Optional.of(product("p1", 3000, 3000, false)));
        when(repository.findGeneralLine(CART, "p1", "sku-B")).thenReturn(Optional.empty());
        when(repository.countEntries(CART)).thenReturn(2);

        AddCartItemResponse res = service.addItem(USER, new AddCartItemRequest("p1", "sku-B", 1));

        verify(repository).insertItem(anyString(), anyString(), eq("p1"), eq("sku-B"), eq(1), any(), any());
        verify(repository, never()).updateQuantity(anyString(), anyInt());
        assertThat(res.skuId()).isEqualTo("sku-B");
        assertThat(res.cartCount()).isEqualTo(2);
    }

    @Test
    void 같은_옵션이면_수량을_늘린다() {
        when(catalog.findOne("p1")).thenReturn(Optional.of(product("p1", 3000, 3000, false)));
        when(repository.findGeneralLine(CART, "p1", "sku-A"))
                .thenReturn(Optional.of(new CartRepository.GeneralLine("e1", "ci1", "sku-A", 2)));

        AddCartItemResponse res = service.addItem(USER, new AddCartItemRequest("p1", "sku-A", 1));

        verify(repository).updateQuantity("ci1", 3);
        verify(repository, never()).insertItem(anyString(), anyString(), anyString(), anyString(), anyInt(), any(), any());
        assertThat(res.quantity()).isEqualTo(3);
        assertThat(res.skuId()).isEqualTo("sku-A");
    }

    @Test
    void 옵션을_안_보내면_기본_SKU로_찾는다() {
        when(catalog.findOne("p1")).thenReturn(Optional.of(product("p1", 3000, 3000, false)));
        when(repository.findGeneralLine(CART, "p1", "p1")).thenReturn(Optional.empty());

        service.addItem(USER, new AddCartItemRequest("p1", null, null));

        verify(repository).findGeneralLine(CART, "p1", "p1");
    }

    @Test
    void 정가만_있고_판매가를_모르면_503_PRODUCT_NOT_READY() {
        when(catalog.findOne("p1")).thenReturn(Optional.of(product("p1", 3000, null, false)));

        assertThatThrownBy(() -> service.addItem(USER, new AddCartItemRequest("p1", null, 1)))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.PRODUCT_NOT_READY);
        verify(repository, never()).lockCart(anyString(), anyString());
    }

    @Test
    void 판매_상태를_모르면_503_PRODUCT_NOT_READY() {
        when(catalog.findOne("p1")).thenReturn(Optional.of(product("p1", 3000, 3000, null)));

        assertThatThrownBy(() -> service.addItem(USER, new AddCartItemRequest("p1", null, 1)))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.PRODUCT_NOT_READY);
    }

    @Test
    void 품절이면_409_PRODUCT_SOLD_OUT() {
        when(catalog.findOne("p1")).thenReturn(Optional.of(product("p1", 3000, 3000, true)));

        assertThatThrownBy(() -> service.addItem(USER, new AddCartItemRequest("p1", null, 1)))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.PRODUCT_SOLD_OUT);
    }

    @Test
    void 품절이면서_판매가도_없으면_503이_아니라_409_PRODUCT_SOLD_OUT() {
        when(catalog.findOne("p1")).thenReturn(Optional.of(product("p1", 3000, null, true)));

        assertThatThrownBy(() -> service.addItem(USER, new AddCartItemRequest("p1", null, 1)))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.PRODUCT_SOLD_OUT);
    }

    // ---------------------------------------------------------------- ORD-005 개수

    @Test
    void 배지_개수는_묶음_수다() {
        when(repository.countEntries(CART)).thenReturn(3);
        when(repository.countLines(CART)).thenReturn(7);

        assertThat(service.count(USER).count()).isEqualTo(3);
    }

    // ---------------------------------------------------------------- ORD-003 같은 구성으로 다시 담기

    @Test
    void 다시_담기는_주문한_SKU로_담는다() {
        when(orders.findOrder("o1")).thenReturn(Optional.of(new OrderRepository.OrderHead("o1", USER, "PAID")));
        when(orders.findGroups("o1")).thenReturn(List.of(new OrderRepository.GroupRow("g1", "PRODUCT", null, null)));
        when(orders.findLines("o1")).thenReturn(List.of(new OrderRepository.LineRow("g1", "p1", "sku-B", 2, null)));
        when(orders.findExclusions("o1")).thenReturn(List.of());
        when(catalog.findMany(anyCollection())).thenReturn(Map.of("p1", product("p1", 3000, 3000, false)));
        when(repository.findGeneralLine(CART, "p1", "sku-B")).thenReturn(Optional.empty());

        service.reorder(USER, "o1");

        verify(repository).findGeneralLine(CART, "p1", "sku-B");
        verify(repository).insertItem(anyString(), anyString(), eq("p1"), eq("sku-B"), eq(2), any(), any());
    }

    @Test
    void 다시_담기에서_SKU가_없던_주문은_기본_SKU() {
        when(orders.findOrder("o1")).thenReturn(Optional.of(new OrderRepository.OrderHead("o1", USER, "PAID")));
        when(orders.findGroups("o1")).thenReturn(List.of(new OrderRepository.GroupRow("g1", "PRODUCT", null, null)));
        when(orders.findLines("o1")).thenReturn(List.of(new OrderRepository.LineRow("g1", "p1", null, 1, null)));
        when(orders.findExclusions("o1")).thenReturn(List.of());
        when(catalog.findMany(anyCollection())).thenReturn(Map.of("p1", product("p1", 3000, 3000, false)));

        service.reorder(USER, "o1");

        verify(repository).insertItem(anyString(), anyString(), eq("p1"), eq("p1"), eq(1), any(), any());
    }

    // ---------------------------------------------------------------- ORD-002 구매 조합 담기 (C-01 결제함·저장 전)

    private void purchasedCombination(String owner) {
        when(purchased.find("pc1")).thenReturn(Optional.of(new PurchasedCombinationRepository.PurchasedRow(
                "pc1", owner, "주말 파스타", "img", 2, null, null, "g1", "FEED", null, "551")));
        when(purchased.findLines("g1")).thenReturn(List.of(
                new PurchasedCombinationRepository.LineRow("p1", "sku-B", "상품 p1", null, "MAIN", 2, null),
                new PurchasedCombinationRepository.LineRow("p2", null, "상품 p2", null, "SIDE", 1, null)));
    }

    @Test
    void 결제만_한_조합은_결제한_구성으로_REORDER_묶음에_담는다() {
        purchasedCombination(USER);
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "p1", product("p1", 3000, 3000, false),
                "p2", product("p2", 1000, 1000, true))); // 품절도 담는다
        when(repository.countEntries(CART)).thenReturn(1);

        CartDto.AddCombinationResponse res = service.addCombination(USER,
                new CartDto.AddCombinationRequest("PURCHASED_COMBINATION", "pc1", null));

        verify(repository).insertEntry(anyString(), eq(CART), eq("REORDER"), eq("pc1"), eq(null), eq("주말 파스타"));
        verify(repository).insertItem(anyString(), anyString(), eq("p1"), eq("sku-B"), eq(2), any(), any());
        verify(outbox).cartItemsAdded(eq(CART), anyLong(), eq(USER), anyString(), eq("REORDER"), eq(2));
        assertThat(res.title()).isEqualTo("주말 파스타");
        assertThat(res.itemCount()).isEqualTo(2);
    }

    @Test
    void 남의_구매_조합은_403이고_담지_않는다() {
        purchasedCombination("someone_else");

        assertThatThrownBy(() -> service.addCombination(USER,
                new CartDto.AddCombinationRequest("PURCHASED_COMBINATION", "pc1", null)))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.FORBIDDEN);
        verify(repository, never()).lockCart(anyString(), anyString());
    }

    @Test
    void 없는_구매_조합은_404_SOURCE_NOT_FOUND() {
        when(purchased.find("nope")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.addCombination(USER,
                new CartDto.AddCombinationRequest("PURCHASED_COMBINATION", "nope", null)))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.SOURCE_NOT_FOUND);
    }
}

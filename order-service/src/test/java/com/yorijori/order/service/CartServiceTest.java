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
import com.yorijori.order.dto.CartView;
import com.yorijori.order.repository.CartRepository;
import com.yorijori.order.repository.OrderRepository;
import com.yorijori.order.repository.OutboxRepository;
import com.yorijori.order.repository.ProductSnapshotRepository;
import com.yorijori.order.repository.PurchasedCombinationRepository;
import com.yorijori.order.repository.SavedCombinationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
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
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 장바구니 담기·다시 담기·개수 (팀 명세 ORD-001·003·005), 수량 경계와 금액 계산 (ORD-004·006·007, WBS 3.11.1).
 * DB는 mock이고 SQL은 따로 PostgreSQL에서 확인했다.
 */
class CartServiceTest {

    private static final String USER = "user_1";
    private static final String CART = Ids.cartId(USER);

    private CatalogClient catalog;
    private CartRepository repository;
    private OrderRepository orders;
    private PurchasedCombinationRepository purchased;
    private OutboxRepository outbox;
    private ProductLookup products;
    private ProductSnapshotRepository snapshots;
    private CartSelection selection;
    private CartService service;

    @BeforeEach
    void setUp() {
        catalog = mock(CatalogClient.class);
        repository = mock(CartRepository.class);
        orders = mock(OrderRepository.class);
        purchased = mock(PurchasedCombinationRepository.class);
        outbox = mock(OutboxRepository.class);
        products = mock(ProductLookup.class);
        selection = mock(CartSelection.class);
        snapshots = mock(ProductSnapshotRepository.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        service = new CartService(catalog, mock(CombinationClient.class), mock(CommunityClient.class), repository,
                snapshots, mock(SavedCombinationRepository.class), purchased, orders,
                outbox, products, selection, tx,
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
        verify(outbox).cartItemsAdded(eq(CART), anyLong(), eq(USER), anyString(), eq("PRODUCT"), eq(1));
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
        verify(outbox).cartItemsAdded(eq(CART), anyLong(), eq(USER), eq("e1"), eq("PRODUCT"), eq(1));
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
    void 조합_담기는_상품_복사본을_상품_ID_오름차순으로_갱신한다() {
        // 조합 안 순서(p9, p1, p5)가 아니라 ID 순서로 잠가야 다른 요청과 교착이 나지 않는다
        when(purchased.find("pc1")).thenReturn(Optional.of(new PurchasedCombinationRepository.PurchasedRow(
                "pc1", USER, "주말 파스타", "img", 3, null, null, "g1", "FEED", null, "551")));
        when(purchased.findLines("g1")).thenReturn(List.of(
                new PurchasedCombinationRepository.LineRow("p9", null, "상품 p9", null, "MAIN", 1, null),
                new PurchasedCombinationRepository.LineRow("p1", null, "상품 p1", null, "SIDE", 1, null),
                new PurchasedCombinationRepository.LineRow("p5", null, "상품 p5", null, "SIDE", 1, null)));
        ProductInfo p1 = product("p1", 1000, 1000, false);
        ProductInfo p5 = product("p5", 1000, 1000, false);
        ProductInfo p9 = product("p9", 1000, 1000, false);
        when(catalog.findMany(anyCollection())).thenReturn(Map.of("p9", p9, "p1", p1, "p5", p5));

        service.addCombination(USER, new CartDto.AddCombinationRequest("PURCHASED_COMBINATION", "pc1", null));

        InOrder order = inOrder(snapshots);
        order.verify(snapshots).upsert(p1);
        order.verify(snapshots).upsert(p5);
        order.verify(snapshots).upsert(p9);
        order.verifyNoMoreInteractions();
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

    // ---------------------------------------------------------------- 3.11.1 수량 경계 (ORD-001 합산, ORD-006 변경)

    private void existingLine(int quantity) {
        when(catalog.findOne("p1")).thenReturn(Optional.of(product("p1", 3000, 3000, false)));
        when(repository.findGeneralLine(CART, "p1", "p1"))
                .thenReturn(Optional.of(new CartRepository.GeneralLine("e1", "ci1", "p1", quantity)));
    }

    @Test
    void 합친_수량이_정확히_99면_담는다() {
        existingLine(98);

        AddCartItemResponse res = service.addItem(USER, new AddCartItemRequest("p1", null, 1));

        verify(repository).updateQuantity("ci1", 99);
        verify(outbox).cartItemsAdded(eq(CART), anyLong(), eq(USER), eq("e1"), eq("PRODUCT"), eq(1));
        assertThat(res.quantity()).isEqualTo(99);
    }

    @Test
    void 합친_수량이_99를_넘으면_400_QUANTITY_ABOVE_MAX이고_수량과_버전을_바꾸지_않는다() {
        existingLine(99);

        assertThatThrownBy(() -> service.addItem(USER, new AddCartItemRequest("p1", null, 1)))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.QUANTITY_ABOVE_MAX);
        verify(repository, never()).updateQuantity(anyString(), anyInt());
        verify(repository, never()).bumpVersion(anyString());
        verify(outbox, never()).cartItemsAdded(anyString(), anyLong(), anyString(), anyString(), anyString(), anyInt());
    }

    @Test
    void 수량을_0으로_바꾸면_400_QUANTITY_BELOW_MIN이고_장바구니를_잠그지_않는다() {
        assertThatThrownBy(() -> service.changeQuantity(USER, "ci1", new CartDto.ChangeQuantityRequest(0)))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.QUANTITY_BELOW_MIN);
        verify(repository, never()).lockCart(anyString(), anyString());
        verify(repository, never()).updateQuantity(anyString(), anyInt());
    }

    @Test
    void 수량을_100으로_바꾸면_400_QUANTITY_ABOVE_MAX이고_장바구니를_잠그지_않는다() {
        assertThatThrownBy(() -> service.changeQuantity(USER, "ci1", new CartDto.ChangeQuantityRequest(100)))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.QUANTITY_ABOVE_MAX);
        verify(repository, never()).lockCart(anyString(), anyString());
        verify(repository, never()).updateQuantity(anyString(), anyInt());
    }

    @Test
    void 수량을_1로_바꾸면_장바구니를_잠그고_저장한_뒤_버전을_올린다() {
        when(repository.findItemOwner("ci1"))
                .thenReturn(Optional.of(new CartRepository.ItemOwner("ci1", "e1", CART, "p1", 5)));
        when(repository.findItemsInEntry("e1")).thenReturn(List.of(row("ci1", "e1", "PRODUCT", "p1", 1)));
        prices(Map.of("p1", shown(3000, 2500, false)));

        CartDto.ChangeQuantityResponse res = service.changeQuantity(USER, "ci1", new CartDto.ChangeQuantityRequest(1));

        verify(repository).lockCart(CART, USER);
        verify(repository).updateQuantity("ci1", 1);
        verify(repository).bumpVersion(CART);
        assertThat(res.quantity()).isEqualTo(1);
        assertThat(res.amount()).isEqualTo(2_500L);
    }

    @Test
    void 남의_장바구니_상품_수량은_403이고_바꾸지_않는다() {
        when(repository.findItemOwner("ci1"))
                .thenReturn(Optional.of(new CartRepository.ItemOwner("ci1", "e1", Ids.cartId("someone_else"), "p1", 5)));

        assertThatThrownBy(() -> service.changeQuantity(USER, "ci1", new CartDto.ChangeQuantityRequest(3)))
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.FORBIDDEN);
        verify(repository, never()).updateQuantity(anyString(), anyInt());
        verify(repository, never()).bumpVersion(anyString());
    }

    // ---------------------------------------------------------------- 3.11.1 장바구니 금액 (ORD-004·006·007)

    private static ProductLookup.Shown shown(Integer price, Integer discount, boolean soldOut) {
        return new ProductLookup.Shown("상품", null, price, discount, soldOut);
    }

    private static CartRepository.ItemRow row(String id, String entryId, String kind, String productId, int quantity) {
        return new CartRepository.ItemRow(id, entryId, kind, productId, productId, quantity, null, null);
    }

    private void prices(Map<String, ProductLookup.Shown> byProduct) {
        when(products.lookup(anyCollection(), anyMap())).thenReturn(new ProductLookup.Result(byProduct, false));
    }

    @Test
    void 일반_상품_수량을_99로_바꾸면_줄_금액은_판매가_곱하기_99이고_조합_금액은_없다() {
        when(repository.findItemOwner("ci1"))
                .thenReturn(Optional.of(new CartRepository.ItemOwner("ci1", "e1", CART, "p1", 1)));
        when(repository.findItemsInEntry("e1")).thenReturn(List.of(row("ci1", "e1", "PRODUCT", "p1", 99)));
        prices(Map.of("p1", shown(3000, 2500, false)));

        CartDto.ChangeQuantityResponse res = service.changeQuantity(USER, "ci1", new CartDto.ChangeQuantityRequest(99));

        verify(repository).updateQuantity("ci1", 99);
        assertThat(res.quantity()).isEqualTo(99);
        assertThat(res.amount()).isEqualTo(2500L * 99);
        assertThat(res.cartCombinationId()).isNull();
        assertThat(res.combinationAmount()).isNull();
    }

    @Test
    void 조합_안_상품_수량을_바꾸면_그_조합의_품절_제외_금액을_다시_계산한다() {
        when(repository.findItemOwner("ci1"))
                .thenReturn(Optional.of(new CartRepository.ItemOwner("ci1", "e1", CART, "p1", 1)));
        when(repository.findItemsInEntry("e1")).thenReturn(List.of(
                row("ci1", "e1", "AI_COMBINATION", "p1", 3),   // 바꾼 줄: 2,500 × 3 = 7,500
                row("ci2", "e1", "AI_COMBINATION", "p2", 2),   // 품절: 금액에서 뺀다
                row("ci3", "e1", "AI_COMBINATION", "p3", 1))); // 500 × 1 = 500
        prices(Map.of(
                "p1", shown(3000, 2500, false),
                "p2", shown(1000, 1000, true),
                "p3", shown(500, 500, false)));

        CartDto.ChangeQuantityResponse res = service.changeQuantity(USER, "ci1", new CartDto.ChangeQuantityRequest(3));

        assertThat(res.amount()).isEqualTo(7_500L);
        assertThat(res.cartCombinationId()).isEqualTo("e1");
        assertThat(res.combinationAmount()).isEqualTo(8_000L);
    }

    @Test
    void 장바구니_조회는_조합_금액과_품절_제외_결제_금액을_나눠_준다() {
        when(repository.findEntries(CART)).thenReturn(List.of(
                new CartRepository.EntryRow("e1", "AI_COMBINATION", "c1", null, "캠핑", false),
                new CartRepository.EntryRow("e2", "PRODUCT", null, null, null, false)));
        when(repository.findItems(CART)).thenReturn(List.of(
                row("ci1", "e1", "AI_COMBINATION", "p1", 2),   // 2,500 × 2 = 5,000
                row("ci2", "e1", "AI_COMBINATION", "p2", 1),   // 품절 1,000
                row("ci3", "e2", "PRODUCT", "p3", 3)));        // 500 × 3 = 1,500
        prices(Map.of(
                "p1", shown(3000, 2500, false),
                "p2", shown(1000, 1000, true),
                "p3", shown(500, 500, false)));

        CartView.Cart cart = service.getCart(USER);

        assertThat(cart.totalCount()).isEqualTo(3);
        assertThat(cart.combinations()).hasSize(1);
        CartView.Combination combo = cart.combinations().get(0);
        assertThat(combo.itemCount()).isEqualTo(2);
        assertThat(combo.amount()).isEqualTo(6_000L);          // 품절도 포함한 조합 금액
        assertThat(combo.payableAmount()).isEqualTo(5_000L);   // 품절을 뺀 결제 금액
        assertThat(cart.items()).singleElement()
                .satisfies(item -> assertThat(item.amount()).isEqualTo(1_500L));
    }

    @Test
    void 선택_합계는_품절을_빼고_수량과_금액을_더하고_할인가가_없으면_정가로_계산한다() {
        when(selection.resolve(CART, List.of("ci3"), List.of("e1"))).thenReturn(new CartSelection.Selected(
                List.of("e1", "e2"),
                List.of(row("ci1", "e1", "AI_COMBINATION", "p1", 2),   // 2,500 × 2 = 5,000
                        row("ci2", "e1", "AI_COMBINATION", "p2", 1),   // 품절: 제외 1건
                        row("ci3", "e2", "PRODUCT", "p3", 3)),         // 할인가 없음: 700 × 3 = 2,100
                List.of()));
        when(repository.countLines(CART)).thenReturn(5);
        prices(Map.of(
                "p1", shown(3000, 2500, false),
                "p2", shown(1000, 1000, true),
                "p3", shown(700, null, false)));

        CartDto.SelectionSummaryResponse res = service.selectionSummary(USER,
                new CartDto.SelectionRequest(List.of("ci3"), List.of("e1")));

        assertThat(res.selectedCount()).isEqualTo(3);
        assertThat(res.totalCount()).isEqualTo(5);
        assertThat(res.payableQuantity()).isEqualTo(5);
        assertThat(res.payableAmount()).isEqualTo(7_100L);
        assertThat(res.excludedSoldOutCount()).isEqualTo(1);
    }

    @Test
    void 아무것도_안_고르면_선택_합계는_0이다() {
        when(selection.resolve(CART, List.of(), List.of()))
                .thenReturn(new CartSelection.Selected(List.of(), List.of(), List.of()));
        when(repository.countLines(CART)).thenReturn(5);

        CartDto.SelectionSummaryResponse res = service.selectionSummary(USER, new CartDto.SelectionRequest(null, null));

        assertThat(res.selectedCount()).isZero();
        assertThat(res.totalCount()).isEqualTo(5);
        assertThat(res.payableQuantity()).isZero();
        assertThat(res.payableAmount()).isZero();
        assertThat(res.excludedSoldOutCount()).isZero();
    }
}

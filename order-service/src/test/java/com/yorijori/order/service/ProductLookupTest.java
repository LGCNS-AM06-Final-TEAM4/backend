package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.client.CatalogClient;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.client.ProductInfo;
import com.yorijori.order.repository.ProductSnapshotRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ORD-025 가격 조회 순서 (팀 명세): product_snapshot 먼저, 복사본에 없을 때만 API-CAT-I01. */
class ProductLookupTest {

    private CatalogClient catalog;
    private ProductSnapshotRepository snapshots;
    private ProductLookup lookup;

    @BeforeEach
    void setUp() {
        catalog = mock(CatalogClient.class);
        snapshots = mock(ProductSnapshotRepository.class);
        lookup = new ProductLookup(catalog, snapshots, mock(TransactionTemplate.class), JsonMapper.builder().build());
    }

    @Test
    void 복사본에_있으면_상품_서비스를_부르지_않는다() {
        when(snapshots.find(anyCollection())).thenReturn(Map.of(
                "p1", new ProductSnapshotRepository.SnapshotRow("p1", "두부", null, 3000, 2500, false)));

        ProductLookup.Result r = lookup.lookupSnapshotFirst(List.of("p1"), Map.of());

        verify(catalog, never()).findMany(anyCollection());
        assertThat(r.get("p1").amount(2)).isEqualTo(5000);
        assertThat(r.get("p1").discountPrice()).isEqualTo(2500);
        assertThat(r.stale()).isFalse();
    }

    @Test
    void 복사본에_없거나_판매_상태를_모르는_상품만_상품_서비스에_묻는다() {
        when(snapshots.find(anyCollection())).thenReturn(Map.of(
                "p1", new ProductSnapshotRepository.SnapshotRow("p1", "두부", null, 3000, 3000, false),
                "p2", new ProductSnapshotRepository.SnapshotRow("p2", "콩나물", null, 1000, 1000, null)));
        when(catalog.findMany(anyCollection())).thenReturn(Map.of(
                "p2", new ProductInfo("p2", null, null, "콩나물", null, List.of(), 1200, null, null, true, 2L, "v2"),
                "p3", new ProductInfo("p3", null, null, "대파", null, List.of(), 2000, null, null, false, 2L, "v2")));

        ProductLookup.Result r = lookup.lookupSnapshotFirst(List.of("p1", "p2", "p3"), Map.of());

        verify(catalog).findMany(List.of("p2", "p3")); // p1은 복사본 값으로 충분해 묻지 않는다
        assertThat(r.get("p1").soldOut()).isFalse();
        assertThat(r.get("p2").soldOut()).isTrue();
        assertThat(r.get("p2").price()).isEqualTo(1200);
        assertThat(r.get("p3").amount(1)).isEqualTo(2000);
    }

    @Test
    void 정가가_없어도_복사본의_판매가로_계산한다_0원이_아니다() {
        // 리뷰 예: price=null, discountPrice=5000, 수량 2 → 처음 조회도 복사본 조회도 10000원
        when(snapshots.find(anyCollection())).thenReturn(Map.of(
                "p1", new ProductSnapshotRepository.SnapshotRow("p1", "두부", null, null, 5000, false)));

        ProductLookup.Result r = lookup.lookupSnapshotFirst(List.of("p1"), Map.of());

        verify(catalog, never()).findMany(anyCollection());
        assertThat(r.get("p1").amount(2)).isEqualTo(10_000);
        assertThat(r.get("p1").discountPrice()).isEqualTo(5000);
        assertThat(r.get("p1").price()).isNull();
    }

    @Test
    void 처음_조회와_복사본_조회의_금액이_같다() {
        ProductInfo live = new ProductInfo("p1", null, null, "두부", null, List.of(), null, 5000, null, false, 1L, "v1");
        when(catalog.findMany(anyCollection())).thenReturn(Map.of("p1", live));
        when(snapshots.find(anyCollection())).thenReturn(Map.of());
        long first = lookup.lookupSnapshotFirst(List.of("p1"), Map.of()).get("p1").amount(2);

        when(snapshots.find(anyCollection())).thenReturn(Map.of(
                "p1", new ProductSnapshotRepository.SnapshotRow("p1", "두부", null, null, 5000, false)));
        long cached = lookup.lookupSnapshotFirst(List.of("p1"), Map.of()).get("p1").amount(2);

        assertThat(first).isEqualTo(10_000);
        assertThat(cached).isEqualTo(first);
    }

    @Test
    void 상품_서비스_장애로_복사본을_대신_쓸_때도_정가가_없으면_판매가로_계산한다() {
        when(catalog.findMany(anyCollection()))
                .thenThrow(new BusinessException(OrderErrorCode.SERVICE_UNAVAILABLE));
        when(snapshots.find(anyCollection())).thenReturn(Map.of(
                "p1", new ProductSnapshotRepository.SnapshotRow("p1", "두부", null, null, 5000, false)));

        ProductLookup.Result r = lookup.lookup(List.of("p1"), Map.of());

        assertThat(r.stale()).isTrue();
        assertThat(r.get("p1").amount(2)).isEqualTo(10_000);
    }

    @Test
    void 조회할_때_상품_복사본을_상품_ID_오름차순으로_갱신한다() {
        // 이 두 ID는 HashMap에 넣으면 5059807, 5059790 순서로 나온다. 그 순서로 잠그면 다른 요청과 교착이 날 수 있다
        TransactionTemplate tx = mock(TransactionTemplate.class);
        doAnswer(inv -> {
            Consumer<TransactionStatus> cb = inv.getArgument(0);
            cb.accept(null);
            return null;
        }).when(tx).executeWithoutResult(any());
        ProductLookup sorting = new ProductLookup(catalog, snapshots, tx, JsonMapper.builder().build());
        ProductInfo a = new ProductInfo("5059790", null, null, "두부", null, List.of(), 1000, null, null, false, 1L, "v1");
        ProductInfo b = new ProductInfo("5059807", null, null, "대파", null, List.of(), 2000, null, null, false, 1L, "v1");
        Map<String, ProductInfo> live = new HashMap<>();
        live.put(b.productId(), b);
        live.put(a.productId(), a);
        when(catalog.findMany(anyCollection())).thenReturn(live);

        sorting.lookup(List.of("5059807", "5059790"));

        InOrder order = inOrder(snapshots);
        order.verify(snapshots).upsert(a);
        order.verify(snapshots).upsert(b);
    }
}

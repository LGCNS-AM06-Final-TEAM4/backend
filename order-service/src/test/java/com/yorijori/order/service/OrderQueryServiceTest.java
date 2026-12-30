package com.yorijori.order.service;

import com.yorijori.order.dto.OrderDto;
import com.yorijori.order.repository.OrderRepository;
import com.yorijori.order.repository.OrderRepository.HistoryItemRow;
import com.yorijori.order.repository.OrderRepository.HistoryLineRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** ORD-013 주문 내역의 대표 사진(thumbnailUrl)과 대신 쓸 사진(fallbackImageUrl). WBS 2.6.9·2.6.10. */
class OrderQueryServiceTest {

    private static final String USER = "user_1";
    private static final OffsetDateTime PAID = OffsetDateTime.of(2026, 12, 29, 1, 0, 0, 0, ZoneOffset.UTC);

    private OrderRepository orders;
    private OrderQueryService service;

    @BeforeEach
    void setUp() {
        orders = mock(OrderRepository.class);
        service = new OrderQueryService(orders);
    }

    private static HistoryLineRow line(String groupKind, String combinationImage, String name, String image, String role) {
        return new HistoryLineRow("o1", "g1", groupKind, "캠핑 조합", combinationImage, name, image, role,
                BigDecimal.valueOf(1000));
    }

    private OrderDto.OrderHistoryItem historyOf(String itemKey, List<HistoryLineRow> lines) {
        when(orders.findHistoryItems(eq(USER), any(), any(), any(), anyInt()))
                .thenReturn(List.of(new HistoryItemRow("o1", PAID, itemKey)));
        when(orders.findHistoryLines(List.of("o1"))).thenReturn(lines);
        when(orders.findPurchasedIdsByGroup(any())).thenReturn(Map.of("g1", "pc1"));
        return service.getHistory(USER, null, null).items().get(0);
    }

    @Test
    void 조합_대표_사진이_없고_첫_줄이_사이드면_메인_사진을_대표와_대신_쓸_사진으로_준다() {
        // AI 조합 [메인1, 메인2, 사이드1] → 메인3 추가 → 메인1·2 뺌 = 저장 순서 [사이드1, 메인3]
        OrderDto.OrderHistoryItem item = historyOf("1g1", List.of(
                line("FEED", null, "사이드1", "https://img/side1.jpg", "SIDE"),
                line("FEED", null, "메인3", "https://img/main3.jpg", "MAIN")));

        assertThat(item.thumbnailUrl()).isEqualTo("https://img/main3.jpg");
        assertThat(item.fallbackImageUrl()).isEqualTo("https://img/main3.jpg");
    }

    @Test
    void 조합_대표_사진이_있으면_대표는_그_사진이고_대신_쓸_사진은_메인_상품_사진() {
        OrderDto.OrderHistoryItem item = historyOf("1g1", List.of(
                line("FEED", "https://s3/feed.jpg", "사이드1", "https://img/side1.jpg", "SIDE"),
                line("FEED", "https://s3/feed.jpg", "메인3", "https://img/main3.jpg", "MAIN")));

        assertThat(item.thumbnailUrl()).isEqualTo("https://s3/feed.jpg");
        assertThat(item.fallbackImageUrl()).isEqualTo("https://img/main3.jpg");
    }

    @Test
    void 일반_상품_항목은_이름과_같은_첫_상품_사진을_대표로_준다() {
        OrderDto.OrderHistoryItem item = historyOf("0", List.of(
                new HistoryLineRow("o1", "g0", "PRODUCT", null, null, "상품A", "https://img/a.jpg", null,
                        BigDecimal.valueOf(1000)),
                new HistoryLineRow("o1", "g0", "PRODUCT", null, null, "상품B", "https://img/b.jpg", null,
                        BigDecimal.valueOf(2000))));

        assertThat(item.representativeName()).isEqualTo("상품A 외 1건");
        assertThat(item.thumbnailUrl()).isEqualTo("https://img/a.jpg");
    }
}

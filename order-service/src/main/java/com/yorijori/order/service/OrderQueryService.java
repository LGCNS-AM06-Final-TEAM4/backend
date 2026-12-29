package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.ImageFallback;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.dto.OrderDto;
import com.yorijori.order.repository.OrderRepository;
import com.yorijori.order.domain.Times;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;

/**
 * 주문 조회 API (팀 API 명세서 v1.0). 읽기만 한다. ORD-013 주문 내역, ORD-014 주문 결과·상세.
 *
 * ORD-013 (팀 명세): 같은 주문도 표시 항목별로 나눈다 — 일반 상품 묶음 1개(PRODUCTS) + 조합마다 1개(COMBINATION).
 *   paidAmount·itemCount는 그 항목 몫만 (주문 전체 금액을 항목마다 중복하지 않음). 조합 항목의 purchaseCombinationIds는 1개.
 * ORD-014 orderType: 조합 그룹이 하나라도 있으면 COMBINATION (혼합 주문 표현은 팀 미정)
 *
 * 외부에 보여 주는 주문은 PAID뿐이다. PENDING(처리 중)·FAILED(실패)는 없는 주문처럼 404.
 * 확인 순서: 없음 → 404, 남의 주문 → 403, PAID 아님 → 404.
 */
@Service
public class OrderQueryService {
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 50;

    private final OrderRepository orders;

    public OrderQueryService(OrderRepository orders) {
        this.orders = orders;
    }

    /**
     * API-ORD-014 주문 결과·상세 조회
     * ① purchase_order ② 소유권·상태 확인 ③ 결제 줄(주문 당시 스냅숏) ④ 이 주문의 purchased_combination
     */
    public OrderDto.OrderDetailResponse getResult(String userId, String orderId) {
        OrderRepository.OrderSummary o = orders.findSummary(orderId)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.ORDER_NOT_FOUND));
        if (!o.userId().equals(userId)) {
            throw new BusinessException(OrderErrorCode.FORBIDDEN);
        }
        if (!"PAID".equals(o.status())) {
            throw new BusinessException(OrderErrorCode.ORDER_NOT_FOUND);
        }
        List<OrderRepository.DetailLine> lines = orders.findDetailLines(orderId);
        List<OrderDto.OrderItem> items = lines.stream().map(l -> new OrderDto.OrderItem(l.productId(), l.skuId(),
                l.name(), l.optionName(), l.imageUrl(), won(l.unitPrice()), l.quantity(), won(l.lineTotal()))).toList();
        boolean combination = lines.stream().anyMatch(l -> !"PRODUCT".equals(l.groupKind()));
        List<OrderDto.PurchasedCombinationRef> purchased = orders.findPurchasedRefs(orderId).stream()
                .map(p -> new OrderDto.PurchasedCombinationRef(p.purchaseCombinationId(), p.title()))
                .toList();
        return new OrderDto.OrderDetailResponse(o.orderId(), format(o.paidAt()), o.status(),
                combination ? "COMBINATION" : "PRODUCTS", won(o.paidTotal()), items, purchased);
    }

    /** NUMERIC(14,2) → 원 단위 정수 (반올림 안전 변환). */
    private static long won(java.math.BigDecimal v) {
        return v == null ? 0 : v.setScale(0, java.math.RoundingMode.HALF_UP).longValue();
    }

    /**
     * API-ORD-013 주문 내역 조회 (마이페이지 최근 주문은 size=1)
     * ① PAID 주문을 paid_at DESC, order_id DESC로 size+1개 읽기 (하나 더 읽어서 다음 페이지가 있는지 안다)
     * ② 그 주문들의 그룹·줄을 한 번에 읽어 itemCount·대표 이름·썸네일 계산
     * cursor = 이 페이지 마지막 주문의 (paid_at, order_id)를 Base64URL로 감싼 값. 앱은 받은 그대로 다시 보낸다.
     */
    public OrderDto.OrderHistoryResponse getHistory(String userId, String cursor, Integer size) {
        int limit = size == null ? DEFAULT_SIZE : size;
        if (limit < 1 || limit > MAX_SIZE) {
            throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, "size: 1~" + MAX_SIZE + " 사이여야 해요.");
        }
        OffsetDateTime afterAt = null;
        String afterId = null;
        String afterKey = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8).split("\\|", 3);
                afterAt = OffsetDateTime.parse(parts[0]);
                afterId = parts[1];
                afterKey = parts[2];
            } catch (RuntimeException e) {
                throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, "cursor: 올바르지 않은 값이에요. 이전 응답의 nextCursor를 그대로 보내 주세요.");
            }
        }

        List<OrderRepository.HistoryItemRow> rows = orders.findHistoryItems(userId, afterAt, afterId, afterKey, limit + 1);
        boolean hasNext = rows.size() > limit;
        List<OrderRepository.HistoryItemRow> page = hasNext ? rows.subList(0, limit) : rows;

        // 이 페이지 주문들의 결제 줄을 한 번에 읽어 (주문, 항목) 별로 나눈다
        List<String> pageIds = page.stream().map(OrderRepository.HistoryItemRow::orderId).distinct().toList();
        Map<String, List<OrderRepository.HistoryLineRow>> linesByItem = new LinkedHashMap<>();
        orders.findHistoryLines(pageIds).forEach(l -> linesByItem
                .computeIfAbsent(l.orderId() + "|" + itemKey(l), k -> new ArrayList<>()).add(l));

        Map<String, String> pcByGroup = orders.findPurchasedIdsByGroup(page.stream()
                .map(OrderRepository.HistoryItemRow::itemKey).filter(k -> !k.equals(PRODUCT_KEY))
                .map(k -> k.substring(1)).toList());

        List<OrderDto.OrderHistoryItem> items = new ArrayList<>();
        for (OrderRepository.HistoryItemRow it : page) {
            List<OrderRepository.HistoryLineRow> lines =
                    linesByItem.getOrDefault(it.orderId() + "|" + it.itemKey(), List.of());
            if (lines.isEmpty()) {
                continue;
            }
            long amount = lines.stream().mapToLong(l -> won(l.lineTotal())).sum();
            boolean combination = !it.itemKey().equals(PRODUCT_KEY);
            // 대표 사진이 깨지거나 없을 때 쓸 사진: 구성 순서(메인 먼저, 그다음 줄 순서)대로 사진이 있는 첫 상품 (ORD-025·ORD-I02와 같은 순서)
            String fallbackImage = ImageFallback.firstUsable(lines.stream()
                    .sorted(java.util.Comparator.comparingInt(l -> "MAIN".equals(l.role()) ? 0 : 1))
                    .map(OrderRepository.HistoryLineRow::productImageUrl).toList());
            String name;
            String thumbnail;
            List<String> pcIds;
            if (combination) {
                OrderRepository.HistoryLineRow first = lines.get(0);
                name = first.titleSnapshot() != null ? first.titleSnapshot() : first.productName();
                // 조합 대표 사진이 없으면 첫 줄이 아니라 메인 먼저 고른 사진 (첫 줄이 사이드일 수 있다, WBS 2.6.10)
                thumbnail = first.combinationImageUrl() != null ? first.combinationImageUrl() : fallbackImage;
                String pc = pcByGroup.get(it.itemKey().substring(1));
                pcIds = pc == null ? List.of() : List.of(pc);
            } else {
                OrderRepository.HistoryLineRow first = lines.get(0);
                name = lines.size() > 1 ? first.productName() + " 외 " + (lines.size() - 1) + "건" : first.productName();
                thumbnail = first.productImageUrl();
                pcIds = List.of();
            }
            items.add(new OrderDto.OrderHistoryItem(it.orderId(), format(it.paidAt()), "PAID", amount, lines.size(),
                    name, thumbnail, fallbackImage, combination ? "COMBINATION" : "PRODUCTS", pcIds));
        }
        String nextCursor = null;
        if (hasNext) {
            OrderRepository.HistoryItemRow last = page.get(page.size() - 1);
            nextCursor = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    (last.paidAt().toString() + "|" + last.orderId() + "|" + last.itemKey()).getBytes(StandardCharsets.UTF_8));
        }
        return new OrderDto.OrderHistoryResponse(items, nextCursor, hasNext);
    }

    private static final String PRODUCT_KEY = "0";

    /** 표시 항목 키: 일반 상품 묶음은 주문마다 하나("0"), 조합은 그룹마다("1" + order_group_id). */
    private static String itemKey(OrderRepository.HistoryLineRow l) {
        return "PRODUCT".equals(l.groupKind()) ? PRODUCT_KEY : "1" + l.orderGroupId();
    }

    private static String format(OffsetDateTime t) {
        return Times.iso(t);
    }
}

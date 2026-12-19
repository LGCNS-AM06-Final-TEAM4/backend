package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.repository.CartRepository;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 체크박스 선택(cartItemIds·cartCombinationIds)을 장바구니 entry로 바꾼다. ORD-007·010·011이 같이 쓴다.
 * 팀 API 명세서 v1.0: 선택 상태는 저장하지 않고 요청마다 ID를 받는다. orders__cart_entry.selected는 쓰지 않는다 (DB-35).
 *
 * 규칙
 * - cartItemIds: 일반 상품(PRODUCT entry)의 줄. 조합 안 줄을 보내면 400 (조합은 통째로만 선택, FN-CART-002)
 * - cartCombinationIds: 조합 entry. 일반 상품 entry를 보내면 400
 * - 장바구니에 없는 ID(남의 것 포함)는 400 VALIDATION_ERROR (팀 명세 ORD-007 "존재하지 않는 ID")
 */
@Component
public class CartSelection {

    private static final String PRODUCT = "PRODUCT";

    /** entryIds: 고른 entry (장바구니 표시 순서). items: 그 entry들의 모든 줄. */
    public record Selected(List<String> entryIds, List<CartRepository.ItemRow> items,
                           List<CartRepository.EntryRow> entries) {}

    private final CartRepository repository;

    public CartSelection(CartRepository repository) {
        this.repository = repository;
    }

    /** 트랜잭션 안에서 부른다 (바꾸는 API는 사용자 잠금 뒤에). */
    public Selected resolve(String cartId, List<String> cartItemIds, List<String> cartCombinationIds) {
        List<CartRepository.EntryRow> entries = repository.findEntries(cartId);
        List<CartRepository.ItemRow> items = repository.findItems(cartId);
        Map<String, CartRepository.EntryRow> entryById = entries.stream()
                .collect(Collectors.toMap(CartRepository.EntryRow::entryId, Function.identity()));
        Map<String, CartRepository.ItemRow> itemById = items.stream()
                .collect(Collectors.toMap(CartRepository.ItemRow::cartItemId, Function.identity()));

        Set<String> chosen = new LinkedHashSet<>();
        for (String id : cartItemIds) {
            CartRepository.ItemRow item = itemById.get(id);
            if (item == null) {
                throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, "cartItemIds: 장바구니에 없는 상품이에요 (" + id + ").");
            }
            if (!PRODUCT.equals(item.entryKind())) {
                throw new BusinessException(OrderErrorCode.VALIDATION_ERROR,
                        "cartItemIds: 조합 안 상품은 조합(cartCombinationIds)으로 선택해 주세요 (" + id + ").");
            }
            chosen.add(item.entryId());
        }
        for (String id : cartCombinationIds) {
            CartRepository.EntryRow e = entryById.get(id);
            if (e == null || PRODUCT.equals(e.entryKind())) {
                throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, "cartCombinationIds: 장바구니에 없는 조합이에요 (" + id + ").");
            }
            chosen.add(id);
        }
        List<CartRepository.EntryRow> chosenEntries = entries.stream().filter(e -> chosen.contains(e.entryId())).toList();
        List<String> entryIds = chosenEntries.stream().map(CartRepository.EntryRow::entryId).toList();
        List<CartRepository.ItemRow> chosenItems = new ArrayList<>(
                items.stream().filter(i -> chosen.contains(i.entryId())).toList());
        return new Selected(entryIds, chosenItems, chosenEntries);
    }
}

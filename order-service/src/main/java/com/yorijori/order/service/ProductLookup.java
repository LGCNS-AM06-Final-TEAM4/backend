package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.client.CatalogClient;
import com.yorijori.order.client.ProductInfo;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.repository.ProductSnapshotRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 화면 표시·금액 계산용 상품 정보 조회 (ORD-004 조회, 006 수량 변경, 007 선택 금액).
 * ① 상품 서비스(API-CAT-I01)에 한 번에 묻고, 받은 값으로 product_snapshot을 갱신한다
 * ② 상품 서비스가 응답하지 않으면 product_snapshot → cart_item.product_payload 순으로 대신 쓰고 stale=true
 * ③ 상품 서비스에 없는 상품(판매 종료)은 품절로 본다
 * 결제(ORD-011)는 이 클래스를 쓰지 않는다. 결제는 대신 값으로 하지 않는다.
 *
 * 담을 때 cart_item.product_payload에 넣는 JSON(payloadOf)도 여기서 만든다.
 */
@Component
public class ProductLookup {

    /** 화면에 보여 줄 상품 정보. */
    public record Shown(String name, String imageUrl, Integer price, Integer discountPrice, boolean soldOut) {
        /** 판매가(할인가 우선) × 수량. 품절이어도 계산한다. */
        public long amount(int quantity) {
            int unit = discountPrice != null ? discountPrice : (price == null ? 0 : price);
            return (long) unit * quantity;
        }
    }

    public record Result(Map<String, Shown> products, boolean stale) {
        public Shown get(String productId) {
            return products.getOrDefault(productId, new Shown(null, null, null, null, true));
        }
    }

    /** cart_item.product_payload 모양: 담는 순간의 상품 정보. */
    record Payload(String name, String imageUrl, Integer price, Integer discountPrice, Boolean soldOut,
                   String skuId, String catalogVersion) {}

    private final CatalogClient catalog;
    private final ProductSnapshotRepository snapshots;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    public ProductLookup(CatalogClient catalog, ProductSnapshotRepository snapshots, TransactionTemplate tx,
                         ObjectMapper json) {
        this.catalog = catalog;
        this.snapshots = snapshots;
        this.tx = tx;
        this.json = json;
    }

    public String payloadOf(ProductInfo p) {
        return json.writeValueAsString(new Payload(p.name(), p.firstImageUrl(), p.price(), p.discountPrice(),
                p.soldOut(), p.skuOrProductId(), p.catalogVersionOrDefault())); // 판매 상태 미확인은 null로 남긴다
    }

    public Result lookup(Collection<String> productIds) {
        return lookup(productIds, Map.of());
    }

    /** payloads: 상품 ID → 그 상품 줄의 product_payload JSON (마지막 대신 값). 없으면 빈 Map. */
    public Result lookup(Collection<String> productIds, Map<String, String> payloads) {
        if (productIds.isEmpty()) {
            return new Result(Map.of(), false);
        }
        boolean stale = false;
        Map<String, ProductInfo> live = Map.of();
        try {
            live = catalog.findMany(productIds);
        } catch (BusinessException e) {
            if (e.getErrorCode() != OrderErrorCode.SERVICE_UNAVAILABLE) {
                throw e;
            }
            stale = true;
        }
        Map<String, ProductSnapshotRepository.SnapshotRow> cached = snapshots.find(productIds);

        Map<String, Shown> shown = new LinkedHashMap<>();
        for (String id : productIds) {
            ProductInfo p = live.get(id);
            if (p != null) {
                shown.put(id, new Shown(p.name(), p.firstImageUrl(), p.price(), p.discountPrice(), p.isSoldOut()));
                continue;
            }
            // 장애면 대신 값 그대로, 상품 서비스에 없는 상품(판매 종료)이면 품절로 표시
            ProductSnapshotRepository.SnapshotRow c = cached.get(id);
            Payload saved = parse(payloads.get(id));
            if (c != null) {
                shown.put(id, new Shown(c.name(), c.imageUrl(), c.listPrice(), c.discountPrice(),
                        !stale || Boolean.TRUE.equals(c.soldOut())));
            } else if (saved != null) {
                shown.put(id, new Shown(saved.name(), saved.imageUrl(), saved.price(), saved.discountPrice(),
                        !stale || Boolean.TRUE.equals(saved.soldOut())));
            } else {
                shown.put(id, new Shown(null, null, null, null, true));
            }
        }
        if (!live.isEmpty()) {
            Map<String, ProductInfo> toCache = new HashMap<>(live);
            tx.executeWithoutResult(status -> toCache.values().forEach(snapshots::upsert));
        }
        return new Result(shown, stale);
    }

    private Payload parse(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            return json.readValue(payload, Payload.class);
        } catch (RuntimeException e) {
            return null; // 형식이 깨진 대신 값은 쓰지 않는다
        }
    }
}

package com.yorijori.order.client;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.OrderErrorCode;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 상품 서비스 조회 (API-CAT-I01). */
@Component
public class CatalogClient {

    private static final int MAX_BATCH = 200;

    private final CatalogApi api;

    public CatalogClient(CatalogApi api) {
        this.api = api;
    }

    /** 상품 하나 조회. 없으면 빈 값. 상품 서비스가 응답하지 않으면 503. */
    public Optional<ProductInfo> findOne(String productId) {
        return Optional.ofNullable(findMany(List.of(productId)).get(productId));
    }

    /**
     * 여러 상품을 한 번에 조회 (API-CAT-I01은 한 번에 최대 200개 → 200개씩 나눠 부름).
     * 없는 상품은 결과 Map에 들어가지 않는다. 상품 서비스가 응답하지 않으면 503.
     */
    public Map<String, ProductInfo> findMany(Collection<String> productIds) {
        List<String> ids = productIds.stream().distinct().toList();
        Map<String, ProductInfo> result = new HashMap<>();
        for (int from = 0; from < ids.size(); from += MAX_BATCH) {
            List<String> part = ids.subList(from, Math.min(from + MAX_BATCH, ids.size()));
            CatalogApi.BatchResponse body = RemoteCall.get(() -> api.findProducts(new CatalogApi.BatchRequest(part)));
            if (body == null || body.items() == null) {
                // 성공 응답인데 data·items가 없으면 "상품 없음"으로 보지 않는다 (규격 위반 → 503)
                throw new BusinessException(OrderErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            body.items().forEach(p -> result.put(p.productId(), p));
        }
        return result;
    }
}

package com.yorijori.order.client;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.OrderErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 조합 서비스 조회 (API-CMB-I01). 없는 조합은 SOURCE_NOT_FOUND, 남의 조합은 FORBIDDEN.
 * 내부 API 키를 X-Internal-Key로 보낸다. 키 값은 로그에 남기지 않는다 (빈 키 경고는 CatalogClient가 기동 때 남긴다).
 */
@Component
public class CombinationClient {

    private final CombinationApi api;
    private final String internalKey;

    public CombinationClient(CombinationApi api, @Value("${clients.internal-key:}") String internalKey) {
        this.api = api;
        this.internalKey = internalKey == null ? "" : internalKey;
    }

    public Composition getSnapshot(String combinationId, String userId) {
        CombinationApi.Snapshot s = RemoteCall.getSource(() -> api.getSnapshot(internalKey, combinationId, userId));
        if (s == null || s.items() == null) {
            throw new BusinessException(OrderErrorCode.SOURCE_NOT_FOUND);
        }
        List<Composition.Item> items = s.items().stream()
                .filter(i -> i.productId() != null && i.quantity() != null && i.quantity() > 0)
                .map(i -> new Composition.Item(i.productId(),
                        i.skuId() == null || i.skuId().isBlank() ? null : i.skuId().trim(), i.quantity(), i.role()))
                .toList();
        return new Composition(s.title(), s.imageUrl(), null,
                s.allergyWarningCount() == null ? 0 : s.allergyWarningCount(),
                s.version(), s.situationKey(), s.mode(), s.servings(), items);
    }
}

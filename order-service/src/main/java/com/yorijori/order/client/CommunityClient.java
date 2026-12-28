package com.yorijori.order.client;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.OrderErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 커뮤니티 서비스 조회 (API-COM-I01). 작성자 닉네임은 저장하지 않으므로 장바구니 조회 때도 부른다.
 * 내부 API 키를 X-Internal-Key로 보낸다. 키 값은 로그에 남기지 않는다 (빈 키 경고는 CatalogClient가 기동 때 남긴다).
 */
@Component
public class CommunityClient {

    private final CommunityApi api;
    private final String internalKey;

    public CommunityClient(CommunityApi api, @Value("${clients.internal-key:}") String internalKey) {
        this.api = api;
        this.internalKey = internalKey == null ? "" : internalKey;
    }

    public Composition getFeedComposition(String feedId) {
        CommunityApi.FeedComposition f = RemoteCall.getSource(() -> api.getComposition(internalKey, feedId));
        if (f == null || f.items() == null) {
            throw new BusinessException(OrderErrorCode.SOURCE_NOT_FOUND);
        }
        List<Composition.Item> items = f.items().stream()
                .filter(i -> i.productId() != null && i.quantity() != null && i.quantity() > 0)
                .map(i -> new Composition.Item(i.productId(), null, i.quantity(), null))
                .toList();
        Integer servings = f.servings() != null && f.servings() >= 1 ? f.servings() : null;
        return new Composition(f.title(), f.imageUrl(), f.authorNickname(), 0, null, null, null, servings, items);
    }
}

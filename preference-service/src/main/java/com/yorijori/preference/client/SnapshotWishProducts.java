package com.yorijori.preference.client;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.security.ServiceRequestAuth;
import com.yorijori.preference.domain.WishProduct;
import com.yorijori.preference.exception.WishErrorCode;
import com.yorijori.preference.service.WishProducts;
import feign.FeignException;
import com.yorijori.preference.repository.WishSnapshotRepository;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class SnapshotWishProducts implements WishProducts {
    private final WishSnapshotRepository snapshots;
    private final WishCatalogApi catalog;
    private final ServiceRequestAuth auth;

    @Override
    public Map<String,WishProduct> lookup(List<String> ids) {
        var result = new HashMap<String,WishProduct>();
        for (int i=0; i<ids.size(); i+=200) {
            List<String> batch = ids.subList(i,Math.min(i+200,ids.size()));
            var missing = snapshots.read(batch,result);
            if (!missing.isEmpty()) supplement(missing,result);
        }
        return result;
    }

    private void supplement(Set<String> missing, Map<String,WishProduct> result) {
        try {
            var headers = new HttpHeaders();
            auth.setInternalKey(headers);
            var response = catalog.batch(headers.getFirst(ServiceRequestAuth.INTERNAL_HEADER),
                    new WishCatalogApi.Request(List.copyOf(missing)));
            if (response == null || !response.success() || response.data() == null
                    || response.data().items() == null || response.data().notFoundIds() == null) throw unavailable();
            for (var item : response.data().items()) {
                if (item == null || !missing.remove(item.productId()) || item.name() == null
                        || item.attributes() == null || item.attributes().stream().anyMatch(a ->
                        a == null || a.attributeId() == null || a.attributeId().isBlank())) throw unavailable();
                String image = item.imageUrls() == null || item.imageUrls().isEmpty() ? null : item.imageUrls().get(0);
                result.put(item.productId(),new WishProduct(item.productId(),item.name(),image,item.price(),
                        item.discountPrice(),item.soldOut(),item.categoryId(),item.attributes().stream()
                        .map(WishCatalogApi.Attribute::attributeId).distinct().sorted().toList(),item.dictionaryVersion()));
            }
            for (String id : response.data().notFoundIds()) if (!missing.remove(id)) throw unavailable();
            if (!missing.isEmpty()) throw unavailable();
        } catch (FeignException | IllegalStateException e) {
            throw unavailable();
        }
    }

    private BusinessException unavailable() {
        return new BusinessException(WishErrorCode.PRODUCT_LOOKUP_UNAVAILABLE);
    }
}

package com.yorijori.catalog.config;

import com.yorijori.catalog.domain.Product;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("catalog.visibility")
public record ProductVisibility(Set<Approval> approvals) {

    public ProductVisibility {
        approvals = approvals == null ? Set.of() : Set.copyOf(approvals);
    }

    // 공개 근거가 없는 상품은 노출하지 않는다. 추천 자격, 추천판 발행 여부와 독립적이다.
    public boolean isPublic(Product product) {
        return product.sourceRevision() >= 0 && !product.productId().isBlank() && !product.catalogVersion().isBlank()
                && approvals.contains(new Approval(product.productId(), product.catalogVersion(), product.sourceRevision()));
    }

    public record Approval(String productId, String catalogVersion, Long sourceRevision) {}
}

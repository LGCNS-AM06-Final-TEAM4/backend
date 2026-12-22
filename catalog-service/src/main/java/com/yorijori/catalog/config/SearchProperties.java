package com.yorijori.catalog.config;

import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("catalog.search")
public record SearchProperties(String tokenKey, String dictionaryVersion, Set<String> allergenCodes,
        List<SafetyApproval> safetyApprovals, boolean ingredientDataReady, String ingredientDictionaryVersion,
        String preferenceUrl, String preferenceAuthorization) {
    public SearchProperties {
        allergenCodes = allergenCodes == null ? Set.of() : Set.copyOf(allergenCodes);
        safetyApprovals = safetyApprovals == null ? List.of() : List.copyOf(safetyApprovals);
    }

    // 빈 상품 알레르기 목록을 '검수 완료'로 추정하지 않는다. 실제 검수 판을 함께 배포한다.
    public record SafetyApproval(String productId, String catalogVersion, long sourceRevision, String dictionaryVersion) {}
}

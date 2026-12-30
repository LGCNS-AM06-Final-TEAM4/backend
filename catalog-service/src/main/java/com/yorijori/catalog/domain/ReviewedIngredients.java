package com.yorijori.catalog.domain;

import com.yorijori.catalog.domain.IngredientImportPlan.Evidence;
import com.yorijori.catalog.domain.IngredientImportPlan.Review;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 마지막 재료 적재 기록으로 확인한 상품별 재료.
 *
 * @param byProduct 확인된 상품만 있다. 빈 목록은 사전에 있는 재료가 없음을 확인한 상품이고, 키가 없으면 미확인이다.
 * @param problem 적재 기록이나 연결을 믿을 수 없는 이유. 없으면 null
 * @param releaseVersion 현재 재료 데이터 전체가 적재한 내용 그대로일 때만 그 적재 버전. 하나라도 다르거나 확인할 수 없으면 null
 */
public record ReviewedIngredients(Map<String, List<String>> byProduct, String problem, String releaseVersion) {
    /**
     * 적재할 때 남긴 manifest의 값. links는 적재한 전체 연결 수다.
     *
     * @param unchanged 버전과 내용 해시가 적재 기록과 같은지
     */
    public record Release(String version, String status, String dictionaryVersion, String catalogVersion, String links,
            boolean unchanged) {}

    public record Link(String productId, String semanticId, boolean active, String dictionaryVersion, Evidence evidence) {}

    public static ReviewedIngredients unknown(String problem) {
        return new ReviewedIngredients(Map.of(), problem, null);
    }

    /** 이 적재 기록을 현재 상품과 사전에 쓸 수 없는 이유. 쓸 수 있으면 null */
    public static String problem(Release release, String dictionaryVersion, String catalogVersion) {
        if (!"PUBLISHED".equals(release.status())) {
            return "마지막 재료 적재 기록이 " + release.status() + " 상태임: " + release.version();
        }
        if (!dictionaryVersion.equals(release.dictionaryVersion()) || !catalogVersion.equals(release.catalogVersion())) {
            return "재료를 검수한 사전·상품 버전이 현재와 다름: " + release.version();
        }
        return null;
    }

    /**
     * 전체 연결 수와 상품별 재료 ID를 모두 적재 기록과 비교한다. 연결이 다른 상품으로 옮겨지거나 다른 재료로 바뀌면 전체 수는 같다.
     *
     * @param links 상품과 재료의 모든 연결
     */
    public static ReviewedIngredients of(Release release, List<Review> reviews, List<Link> links) {
        if (!Integer.toString(links.size()).equals(release.links())) {
            return unknown("재료 연결 수가 적재 기록과 다름: 기록 " + release.links() + ", 현재 " + links.size());
        }
        Map<String, Review> verified = new HashMap<>();
        Map<String, List<String>> result = new HashMap<>();
        for (Review review : reviews) {
            if ("COMPLETE".equals(review.ingredientInfoStatus()) && !blank(review.labelText())
                    && !blank(review.reviewer()) && !blank(review.reviewedAt())) {
                verified.put(review.productId(), review);
                result.put(review.productId(), new ArrayList<>());
            }
        }
        var invalid = new TreeSet<String>();
        for (Link link : links) {
            Review review = verified.get(link.productId());
            if (review == null) {
                continue;
            }
            if (valid(link, review, release.dictionaryVersion())) {
                result.get(link.productId()).add(link.semanticId());
            } else {
                invalid.add(link.productId());
            }
        }
        result.forEach((productId, ids) -> {
            // 재료 ID를 남기지 않은 이전 기록도 확인할 수 없는 상품이다. 빈 목록으로 보지 않는다.
            var expected = verified.get(productId).ingredientIds();
            if (expected == null || !new HashSet<>(expected).equals(new HashSet<>(ids))) {
                invalid.add(productId);
            }
        });
        // 잘못된 연결만 빼면 재료가 빠진 목록이 확인된 목록으로 나간다.
        result.keySet().removeAll(invalid);
        return new ReviewedIngredients(result, invalid.isEmpty() ? null : "재료 연결이 적재 기록과 다르거나 잘못된 상품 " + invalid.size()
                + "개: " + invalid.stream().limit(5).toList(), invalid.isEmpty() && release.unchanged() ? release.version() : null);
    }

    private static boolean valid(Link link, Review review, String dictionaryVersion) {
        String text = link.evidence().text();
        return link.active() && dictionaryVersion.equals(link.dictionaryVersion())
                && !blank(text) && review.labelText().contains(text)
                && link.evidence().equals(new Evidence("INGREDIENT_LABEL", text, review.reviewer(), review.reviewedAt()));
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}

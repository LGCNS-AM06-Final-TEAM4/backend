package com.yorijori.catalog.domain;

import com.yorijori.catalog.dto.IngredientImportFile;
import com.yorijori.catalog.exception.IngredientImportException;
import com.yorijori.common.exception.BusinessException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 검수 파일에서 승인한 행만 골라 DB에 넣을 모양으로 바꾼다. 오류가 하나라도 있으면 전부 거부한다. */
public record IngredientImportPlan(List<Ingredient> ingredients, List<Alias> aliases, List<Link> links, List<Review> reviews,
        int excludedIngredients, int excludedProducts, int excludedLinks) {
    private static final Pattern SEMANTIC_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,29}");

    public record Ingredient(String semanticId, String canonicalName, String normalizedName) {}

    public record Alias(String semanticId, String aliasName, String normalizedAlias) {}

    public record Link(String productId, String semanticId, Evidence evidence) {}

    public record Evidence(String type, String text, String reviewer, String reviewedAt) {}

    /**
     * ingredientInfoStatus가 COMPLETE이고 연결이 없으면 확인된 빈 목록, INCOMPLETE면 미확인이다.
     *
     * @param ingredientIds 검수한 재료 ID 전체. 발행할 때 현재 연결과 비교한다. null이면 비교할 근거가 없다
     */
    public record Review(String productId, String ingredientInfoStatus, String labelText, String reviewer, String reviewedAt,
            List<String> ingredientIds) {}

    /**
     * 파일과 대조할 현재 DB 값.
     *
     * @param attributeDictionary 속성 정의가 있고 현재 상품이 쓰는 사전인지. 알레르기 사전에는 속성 정의가 없다
     * @param productVersions 삭제되지 않은 상품의 ID와 상품 데이터 버전
     * @param attributeIds 모든 사전판의 상품 속성 ID
     * @param ingredientNames 이미 있는 재료의 semantic_id와 정규화한 표준명. 비활성 재료도 포함한다
     */
    public record Current(boolean dictionaryPublished, boolean attributeDictionary, Map<String, String> productVersions,
            Set<String> attributeIds, Map<String, String> ingredientNames) {}

    public static IngredientImportPlan of(IngredientImportFile file, Current current) {
        return new Builder(file, current).build();
    }

    private static final class Builder {
        private final IngredientImportFile file;
        private final Current current;
        private final List<String> errors = new ArrayList<>();
        private final List<Ingredient> ingredients = new ArrayList<>();
        private final List<Alias> aliases = new ArrayList<>();
        private final List<Link> links = new ArrayList<>();
        private final List<Review> reviews = new ArrayList<>();
        /** 파일에 있는 모든 재료. 값은 승인 여부다. */
        private final Map<String, Boolean> approvals = new HashMap<>();
        /** 띄어쓰기를 뺀 이름이 가리키는 재료. 한 이름이 두 재료를 가리키면 검색과 제약이 섞인다. */
        private final Map<String, String> owners = new HashMap<>();
        private int excludedIngredients;
        private int excludedProducts;
        private int excludedLinks;

        private Builder(IngredientImportFile file, Current current) {
            this.file = file;
            this.current = current;
        }

        private IngredientImportPlan build() {
            check(IngredientImportFile.SCHEMA_VERSION.equals(file.schemaVersion()), "지원하지 않는 schemaVersion: " + file.schemaVersion());
            check(current.dictionaryPublished(), "발행된 사전이 아님: " + file.dictionaryVersion());
            check(current.attributeDictionary(), "상품이 쓰는 속성 사전이 아님: " + file.dictionaryVersion());
            if (file.ingredients() == null || file.products() == null) {
                errors.add("ingredients와 products는 필수");
                throw new IngredientImportException(errors);
            }
            file.ingredients().forEach(this::ingredient);
            // 승인 재료가 없는 파일을 받으면 기존 재료가 모두 비활성이 된다.
            check(!ingredients.isEmpty(), "승인한 재료가 없음");
            Set<String> seen = new HashSet<>();
            file.products().forEach(product -> product(product, seen));
            // 파일에 없는 상품의 연결도 지우므로 그 상품의 버전도 확인한다. products가 비어 있어도 마찬가지다.
            check(!current.productVersions().isEmpty(), "현재 상품이 없음");
            long different = current.productVersions().entrySet().stream()
                    .filter(product -> !seen.contains(product.getKey()) && !product.getValue().equals(file.catalogVersion())).count();
            check(different == 0, "파일에 없는 상품 " + different + "개의 상품 데이터 버전이 파일과 다름 (파일 " + file.catalogVersion() + ")");
            if (!errors.isEmpty()) {
                throw new IngredientImportException(errors);
            }
            return new IngredientImportPlan(ingredients, aliases, links, reviews, excludedIngredients, excludedProducts, excludedLinks);
        }

        private void ingredient(IngredientImportFile.Ingredient row) {
            if (row == null || row.semanticId() == null || !SEMANTIC_ID.matcher(row.semanticId()).matches()) {
                errors.add("잘못된 semanticId: " + (row == null ? null : row.semanticId()));
                return;
            }
            String id = row.semanticId();
            boolean approved = "APPROVED".equals(row.approvalStatus());
            check(approved || "UNAPPROVED".equals(row.approvalStatus()), "재료 " + id + ": 잘못된 approvalStatus " + row.approvalStatus());
            if (approvals.putIfAbsent(id, approved) != null) {
                errors.add("재료 " + id + ": semanticId 중복");
                return;
            }
            check(!current.attributeIds().contains(id), "재료 " + id + ": 상품 속성 ID를 semanticId로 쓸 수 없음");
            if (!approved) {
                excludedIngredients++;
                return;
            }
            String name = name(id, "표준명", row.canonicalName());
            if (name == null) {
                return;
            }
            // 사용자 제약이 semantic_id로 저장돼 있어 같은 ID의 뜻을 바꾸지 않는다.
            String before = current.ingredientNames().get(id);
            check(before == null || before.equals(name), "재료 " + id + ": 표준명이 '" + before + "'에서 '" + name + "'로 바뀜. 새 semanticId가 필요함");
            ingredients.add(new Ingredient(id, row.canonicalName().strip(), name));

            Set<String> own = new HashSet<>(Set.of(name));
            for (String alias : row.aliases() == null ? List.<String>of() : row.aliases()) {
                String normalized = name(id, "별칭", alias);
                if (normalized == null) {
                    continue;
                }
                if (own.add(normalized)) {
                    aliases.add(new Alias(id, alias.strip(), normalized));
                } else {
                    errors.add("재료 " + id + ": 별칭 중복 " + alias);
                }
            }
        }

        private String name(String id, String label, String value) {
            String normalized;
            try {
                normalized = SearchText.keyword(value);
            } catch (BusinessException e) {
                errors.add("재료 " + id + ": 잘못된 " + label + " " + value);
                return null;
            }
            String owner = owners.putIfAbsent(normalized.replace(" ", ""), id);
            check(owner == null || owner.equals(id), "재료 " + id + ": " + label + " '" + value + "'이 재료 " + owner + "와 겹침");
            return normalized;
        }

        private void product(IngredientImportFile.Product row, Set<String> seen) {
            if (row == null || blank(row.productId())) {
                errors.add("productId 누락");
                return;
            }
            String id = row.productId();
            if (!seen.add(id)) {
                errors.add("상품 " + id + ": productId 중복");
                return;
            }
            String version = current.productVersions().get(id);
            if (version == null) {
                errors.add("상품 " + id + ": 없거나 삭제된 상품");
            } else {
                check(version.equals(file.catalogVersion()), "상품 " + id + ": 상품 데이터 버전이 다름 (파일 " + file.catalogVersion() + ", 현재 " + version + ")");
            }
            if ("UNVERIFIED".equals(row.reviewStatus())) {
                excludedProducts++;
                excludedLinks += row.ingredients() == null ? 0 : row.ingredients().size();
                reviews.add(new Review(id, "INCOMPLETE", null, null, null, null));
                return;
            }
            if (!"VERIFIED".equals(row.reviewStatus())) {
                errors.add("상품 " + id + ": 잘못된 reviewStatus " + row.reviewStatus());
                return;
            }
            if (blank(row.labelText()) || blank(row.reviewer()) || !instant(row.reviewedAt()) || row.ingredients() == null) {
                errors.add("상품 " + id + ": 검수한 상품에는 labelText, reviewer, reviewedAt(UTC), ingredients가 필요함");
                return;
            }
            Set<String> linked = new HashSet<>();
            row.ingredients().forEach(link -> link(row, link, linked));
            reviews.add(new Review(id, "COMPLETE", row.labelText(), row.reviewer(), row.reviewedAt(), linked.stream().sorted().toList()));
        }

        private void link(IngredientImportFile.Product product, IngredientImportFile.Link link, Set<String> linked) {
            String where = "상품 " + product.productId() + ": ";
            if (link == null || link.semanticId() == null || !approvals.containsKey(link.semanticId())) {
                errors.add(where + "파일에 없는 재료 " + (link == null ? null : link.semanticId()));
                return;
            }
            // 연결만 빼고 넣으면 일부 재료가 빠진 상품이 확인된 상품으로 남는다.
            check(approvals.get(link.semanticId()), where + "승인하지 않은 재료 " + link.semanticId());
            check(linked.add(link.semanticId()), where + "재료 중복 " + link.semanticId());
            check(!blank(link.evidenceText()) && product.labelText().contains(link.evidenceText()),
                    where + "재료 " + link.semanticId() + "의 근거가 원재료 표시에 없음");
            links.add(new Link(product.productId(), link.semanticId(),
                    new Evidence("INGREDIENT_LABEL", link.evidenceText(), product.reviewer(), product.reviewedAt())));
        }

        private void check(boolean condition, String error) {
            if (!condition) {
                errors.add(error);
            }
        }

        private static boolean blank(String value) {
            return value == null || value.isBlank();
        }

        private static boolean instant(String value) {
            try {
                return value != null && Instant.parse(value) != null;
            } catch (DateTimeException e) {
                return false;
            }
        }
    }
}

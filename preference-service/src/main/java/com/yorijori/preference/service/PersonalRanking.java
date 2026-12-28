package com.yorijori.preference.service;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** ALG v5.11 전체 정렬. 동일 판에서 안전·판매·범위 검증을 마친 상품만 입력한다. */
final class PersonalRanking {
    record Category(String home, String subcategory) {
        boolean complete() {
            return home != null && !home.isBlank() && subcategory != null && !subcategory.isBlank();
        }
    }

    record Product(String id, Category category, List<String> attributes, String department,
                   String type, Long priceKrw, double onboarding) {
        Product {
            if (id == null || id.isBlank() || !Double.isFinite(onboarding)
                    || (priceKrw != null && priceKrw < 0)) throw new IllegalArgumentException();
            Objects.requireNonNull(category);
            attributes = List.copyOf(attributes);
            if (new HashSet<>(attributes).size() != attributes.size()) throw new IllegalArgumentException();
        }
    }

    record Score(double onboarding, double behavior, double pricePenalty, double modalSimilarity) {
        double total() {
            return 0.5 * onboarding + 0.5 * behavior - 0.3 * pricePenalty - 0.3 * modalSimilarity;
        }

        long rankKey() {
            return (long) Math.floor(total() * 1e8 + 0.5);
        }
    }

    record Ranked(Product product, Score score) {}
    private record PriceGroup(String department, String type) {}
    private record Dislike(String product, Set<String> attributes) {}

    private final Map<String, Double> weights = new HashMap<>();
    private final Map<PriceGroup, long[]> prices = new HashMap<>();
    private final List<Dislike> dislikes;

    PersonalRanking(ContextActivity activity) {
        for (var w : activity.general().attributeWeights()) {
            weights.put(w.attributeId(), Double.parseDouble(w.weight()));
        }
        for (var group : activity.price().groups()) {
            prices.put(new PriceGroup(group.departmentId(), group.productTypeId()),
                    group.observations().stream().mapToLong(o -> Long.parseLong(o.priceKrw())).sorted().toArray());
        }
        dislikes = activity.modal().events().stream()
                .map(e -> new Dislike(e.productId(), Set.copyOf(e.frozenAttributeIds()))).toList();
    }

    List<Ranked> rank(List<Product> eligible) {
        var ids = new HashSet<String>();
        var result = new ArrayList<Ranked>();
        for (var p : eligible) {
            if (!ids.add(p.id())) throw new IllegalArgumentException("duplicate product");
            result.add(new Ranked(p, score(p)));
        }
        result.sort(Comparator.comparingLong((Ranked r) -> r.score().rankKey()).reversed()
                .thenComparing(r -> r.product().id().getBytes(StandardCharsets.UTF_8), Arrays::compareUnsigned));
        return List.copyOf(result);
    }

    record Contribution(String attributeId, double value) {}

    Optional<Contribution> strongest(Product product) {
        Contribution best = null;
        for (String id : product.attributes()) {
            double value = 0.5 * weights.getOrDefault(id, 0.0) / product.attributes().size();
            if (value > 0 && (best == null || value > best.value()
                    || value == best.value() && CatalogVerifier.compareIds(id, best.attributeId()) < 0)) {
                best = new Contribution(id, value);
            }
        }
        return Optional.ofNullable(best);
    }

    Score score(Product p) {
        double sum = 0;
        for (var attr : p.attributes()) sum += weights.getOrDefault(attr, 0.0);
        double behavior = p.attributes().isEmpty() ? 0 : sum / p.attributes().size();
        return new Score(p.onboarding(), behavior, penalty(p), similarity(p));
    }

    private double penalty(Product p) {
        var observations = prices.get(new PriceGroup(p.department(), p.type()));
        if (observations == null) return 0;
        if (p.priceKrw() == null) throw new IllegalArgumentException("missing comparison price");
        // 동일 금액의 모든 관측까지 포함하는 경험 누적분포.
        int lo = 0, hi = observations.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (observations[mid] <= p.priceKrw()) lo = mid + 1;
            else hi = mid;
        }
        return (double) lo / observations.length;
    }

    private double similarity(Product p) {
        double max = 0;
        for (var event : dislikes) {
            if (event.product().equals(p.id())) return 1;
            int intersection = 0;
            for (var attr : p.attributes()) if (event.attributes().contains(attr)) intersection++;
            if (intersection > 0) {
                int union = p.attributes().size() + event.attributes().size() - intersection;
                max = Math.max(max, (double) intersection / union);
            }
        }
        return max;
    }
}

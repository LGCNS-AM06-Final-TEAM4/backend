package com.yorijori.catalog.service;

import com.yorijori.catalog.config.SearchProperties;
import com.yorijori.catalog.domain.ProductPrice;
import com.yorijori.catalog.domain.SaleStatus;
import com.yorijori.catalog.domain.SearchProduct.Allergen;
import com.yorijori.catalog.dto.RecommendationItem;
import com.yorijori.catalog.dto.RecommendationItem.Price;
import com.yorijori.catalog.repository.RecommendationReleaseRepository;
import com.yorijori.catalog.repository.RecommendationSourceRepository;
import com.yorijori.catalog.repository.RecommendationSourceRepository.Dictionary;
import com.yorijori.catalog.repository.RecommendationSourceRepository.Product;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.erdtman.jcs.JsonCanonicalizer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 현재 상품 데이터를 검증해 추천용 발행판(API-CAT-I05)을 만든다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecommendationPublisher {
    /** 홈분류 경로대응표 v1.0(home-categories.json). */
    private static final String MAPPING_VERSION = "home-category-v1.0";

    private final RecommendationSourceRepository source;
    private final RecommendationReleaseRepository releases;
    private final SearchProperties properties;
    private final JsonMapper json;

    /**
     * 내용이 바뀌었을 때만 새 발행판을 만든다. 버전은 내용으로 정하므로 같은 내용은 같은 버전이고 한 번 발행한 내용은 바뀌지 않는다.
     *
     * @throws IllegalStateException 발행할 수 없는 데이터일 때. 이미 발행한 판은 그대로 둔다.
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public void publish() {
        String allergenVersion = properties.dictionaryVersion();
        if (allergenVersion == null || allergenVersion.isBlank() || !releases.tryLock()) {
            return;
        }
        List<Product> products = source.products();
        Dictionary dictionary = verify(products, allergenVersion);
        String items = json.writeValueAsString(items(products, dictionary.version(), allergenVersion));
        String manifest = json.createObjectNode()
                .put("dictionaryVersion", dictionary.version()).put("dictionaryContentSha256", dictionary.contentSha256())
                .put("popularityVersion", products.get(0).catalogVersion()).put("mappingVersion", MAPPING_VERSION)
                .put("itemCount", products.size()).put("manifestHash", canonicalSha256(items)).toString();
        String version = RecommendationReleaseRepository.PREFIX + canonicalSha256(manifest).substring(0, 32);

        if (releases.current().filter(now -> now.version().equals(version)).isEmpty()) {
            var existing = releases.find(version);
            if (existing.isEmpty()) {
                releases.insert(version, manifest, items);
            } else if ("PUBLISHED".equals(existing.get().status())) {
                releases.touch(version);
            } else {
                log.warn("철회한 추천용 발행판과 내용이 같아 발행하지 않습니다. version={}", version);
                return;
            }
            releases.makeCurrent(version);
            log.info("추천용 발행판을 발행했습니다. version={}, itemCount={}", version, products.size());
        }
        releases.deleteSuperseded(RecommendationSnapshotService.CURSOR_HOURS);
    }

    private Dictionary verify(List<Product> products, String allergenVersion) {
        require(source.publishedDictionary(allergenVersion), "발행된 알레르기 사전이 없습니다: " + allergenVersion);
        require(!products.isEmpty(), "상품이 없습니다");
        long versions = products.stream().map(Product::catalogVersion).distinct().count();
        require(versions == 1, "상품 데이터 버전이 " + versions + "개입니다");
        long unmapped = products.stream().filter(p -> p.categoryId() == null).count();
        require(unmapped == 0, "카테고리가 없는 상품이 " + unmapped + "개입니다");
        var dictionaries = source.usedDictionaries();
        require(dictionaries.size() == 1, "상품이 쓰는 발행된 속성·재료 사전이 " + dictionaries.size() + "개입니다");
        return dictionaries.get(0);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new IllegalStateException("추천용 발행판을 만들 수 없습니다. " + reason);
        }
    }

    private List<RecommendationItem> items(List<Product> products, String dictionaryVersion, String allergenVersion) {
        var kinds = source.matchEligibleAttributes(dictionaryVersion);
        var attributes = source.attributeIds(dictionaryVersion);
        var ingredients = source.ingredientIds(dictionaryVersion);
        var allergens = source.allergens();
        return products.stream().map(p -> {
            var candidates = p.matchCandidateIds() != null ? p.matchCandidateIds()
                    : attributes.getOrDefault(p.productId(), List.of());
            var attributeIds = candidates.stream().filter(kinds::containsKey).distinct().sorted().toList();
            var productTypeId = attributeIds.stream().filter(id -> "product_type".equals(kinds.get(id))).findFirst();
            var found = allergens.getOrDefault(p.productId(), List.of());
            var popularity = p.popularityScore() != null && Double.isFinite(p.popularityScore()) ? p.popularityScore() : null;
            return new RecommendationItem(p.productId(), Long.toString(p.sourceRevision()), recommendable(p),
                    SaleStatus.from(p.soldOut()), p.department(), p.categoryId(), p.categoryName(), p.categoryId(),
                    null, productTypeId.orElse(null), attributeIds, new Price(ProductPrice.won(p.priceKrw()), "KRW"),
                    popularity, reviewed(found) ? "COMPLETE" : "INCOMPLETE", allergenVersion,
                    ingredients.getOrDefault(p.productId(), List.of()),
                    found.stream().map(Allergen::allergenCode).distinct().toList(), found);
        }).toList();
    }

    /** 원천이 추천 불가로 정한 상품은 제외하고, 원천 값이 없으면 적재 배치가 정한 후보 여부를 따른다. */
    private static boolean recommendable(Product product) {
        return product.recommendable() != null ? product.recommendable() : product.batchCandidate();
    }

    /**
     * 상품 검색(ProductSearchService.reviewed)과 같은 규칙이다. 알레르기 정보가 없으면 '알레르기 없음'으로 추정하지 않는다.
     * 재료 연결이 검수됐는지는 저장하는 곳이 없어 여기서 판단하지 않는다. ingredientIds가 비어도 COMPLETE일 수 있다.
     */
    private boolean reviewed(List<Allergen> allergens) {
        return !allergens.isEmpty() && allergens.stream().allMatch(a -> "VERIFIED".equals(a.verificationStatus())
                && properties.allergenCodes().contains(a.allergenCode())
                && ("CONTAINS".equals(a.relationType()) || "MAY_CONTAIN".equals(a.relationType())));
    }

    /** RFC 8785 형식으로 바꾼 JSON의 SHA-256. 받는 서비스가 같은 방법으로 다시 계산해 비교한다. */
    private static String canonicalSha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(new JsonCanonicalizer(value).getEncodedUTF8()));
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}

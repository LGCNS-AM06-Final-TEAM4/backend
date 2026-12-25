package com.yorijori.catalog.repository;

import static com.yorijori.catalog.domain.QProductAllergenEntity.productAllergenEntity;
import static com.yorijori.catalog.domain.QProductEntity.productEntity;

import com.querydsl.core.types.OrderSpecifier;
import com.querydsl.core.types.dsl.BooleanExpression;
import com.querydsl.core.types.dsl.CaseBuilder;
import com.querydsl.core.types.dsl.Expressions;
import com.querydsl.core.types.dsl.NumberExpression;
import com.querydsl.core.types.dsl.StringExpression;
import com.querydsl.jpa.JPAExpressions;
import com.querydsl.jpa.impl.JPAQueryFactory;
import com.yorijori.catalog.domain.ProductEntity;
import com.yorijori.catalog.domain.QProductAllergenEntity;
import com.yorijori.catalog.domain.SearchProduct;
import com.yorijori.catalog.domain.SearchProduct.Allergen;
import com.yorijori.catalog.service.ProductSearchService.Sort;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

/** 상품 검색의 조건과 정렬을 DB에서 처리합니다. 규칙은 자동완성이 쓰는 SearchText·ProductPrice와 같아야 합니다. */
@Repository
@RequiredArgsConstructor
public class ProductSearchQueryRepository {

    /** SearchText가 공백으로 보는 글자 */
    private static final String SPACES =
            "[\\u0009-\\u000D\\u0020\\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+";

    private final JPAQueryFactory query;

    /** 상품명이나 브랜드에 검색어가 들어 있는 상품. keyword는 SearchText.keyword로 정규화한 값이어야 합니다. */
    public List<SearchProduct> search(String keyword, Sort sort) {
        return find(containsKeyword(productEntity.name, keyword).or(containsKeyword(productEntity.brand, keyword)),
                order(sort));
    }

    /** 삭제되지 않은 상품만 돌려줍니다. */
    public List<SearchProduct> findByIds(Collection<String> ids) {
        return ids.isEmpty() ? List.of() : find(productEntity.productId.in(ids));
    }

    /** 알레르기 정보가 하나 이상 있고 모두 검수된 상품이 있는지 봅니다. 규칙은 ProductSearchService.reviewed와 같아야 합니다. */
    public boolean existsReviewed(Collection<String> knownCodes) {
        QProductAllergenEntity unreviewed = new QProductAllergenEntity("unreviewed");
        return query.selectOne().from(productAllergenEntity)
                .join(productEntity).on(productEntity.productId.eq(productAllergenEntity.productId))
                .where(productEntity.deletedAt.isNull(),
                        JPAExpressions.selectOne().from(unreviewed)
                                .where(unreviewed.productId.eq(productEntity.productId),
                                        unreviewed.verificationStatus.ne("VERIFIED")
                                                .or(unreviewed.allergenCode.notIn(knownCodes))
                                                .or(unreviewed.relationType.notIn("CONTAINS", "MAY_CONTAIN")))
                                .notExists())
                .fetchFirst() != null;
    }

    /** 알레르기까지 한 번에 읽습니다. 따로 읽으면 검색 조건을 두 번 계산합니다. */
    private List<SearchProduct> find(BooleanExpression condition, OrderSpecifier<?>... orders) {
        return query.selectFrom(productEntity)
                .leftJoin(productEntity.allergens, productAllergenEntity).fetchJoin()
                .where(productEntity.deletedAt.isNull(), condition)
                .orderBy(orders)
                .orderBy(idOrder(), productAllergenEntity.allergenCode.asc(), productAllergenEntity.relationType.asc())
                .fetch().stream().map(ProductSearchQueryRepository::toSearchProduct).toList();
    }

    private static OrderSpecifier<?> order(Sort sort) {
        return switch (sort) {
            case POPULAR -> finitePopularity().desc().nullsLast();
            case PRICE_ASC -> knownPrice().asc().nullsLast();
            case PRICE_DESC -> knownPrice().desc().nullsLast();
        };
    }

    /** SearchText.compareIds와 같은 코드 포인트 순서 */
    private static OrderSpecifier<String> idOrder() {
        return Expressions.stringTemplate("sql('? collate \"C\"', {0})", productEntity.productId).asc();
    }

    /** 무한대와 NaN은 점수가 없는 것으로 봅니다. */
    private static NumberExpression<Double> finitePopularity() {
        return new CaseBuilder()
                .when(productEntity.popularityScore.between(-Double.MAX_VALUE, Double.MAX_VALUE))
                .then(productEntity.popularityScore)
                .otherwise((Double) null);
    }

    /** ProductPrice.won과 같이 음수나 소수 가격은 모르는 가격으로 봅니다. */
    private static NumberExpression<BigDecimal> knownPrice() {
        return new CaseBuilder()
                .when(productEntity.priceKrw.goe(BigDecimal.ZERO).and(productEntity.priceKrw.eq(productEntity.priceKrw.floor())))
                .then(productEntity.priceKrw)
                .otherwise((BigDecimal) null);
    }

    /**
     * SearchText.normalize와 같은 규칙으로 비교합니다(NFKC, 연속 공백을 한 칸으로, 소문자). %와 _도 글자 그대로 찾습니다.
     * 공백 정리는 느려서 검색어에 공백이 있을 때만 합니다. 공백이 없는 검색어는 정리하지 않아도 결과가 같습니다.
     * pg_unicode_fast는 DB의 언어 설정과 상관없이 유니코드 규칙으로 소문자를 만듭니다(PostgreSQL 18부터).
     */
    private static BooleanExpression containsKeyword(StringExpression text, String keyword) {
        String normalized = "normalize(?, NFKC)";
        if (keyword.contains(" ")) {
            normalized = "regexp_replace(" + normalized + ", ''" + SPACES + "'', '' '', ''g'')";
        }
        return Expressions.stringTemplate(
                "cast(sql('lower(" + normalized + " collate \"pg_unicode_fast\")', {0}) as string)", text).contains(keyword);
    }

    private static SearchProduct toSearchProduct(ProductEntity p) {
        List<Allergen> allergens = p.getAllergens().stream()
                .map(a -> new Allergen(a.getAllergenCode(), a.getRelationType(), a.getVerificationStatus())).toList();
        return new SearchProduct(p.getProductId(), p.getName(), p.getBrand(), p.getImageUrl(), p.getListPriceKrw(),
                p.getPriceKrw(), p.getSoldOut(), p.getRating(), p.getReviewCount(), p.getPopularityScore(),
                p.getCategoryId(), p.getCategoryPath(), p.getModeScope(), p.getSemanticId(), p.getCatalogVersion(),
                p.getSourceRevision(), allergens);
    }
}

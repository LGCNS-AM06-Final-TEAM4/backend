package com.yorijori.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.yorijori.catalog.domain.SearchProduct;
import com.yorijori.catalog.domain.SearchText;
import com.yorijori.catalog.repository.ProductSearchQueryRepository;
import com.yorijori.catalog.repository.SearchRepository;
import com.yorijori.catalog.service.ProductSearchService;
import com.yorijori.catalog.service.ProductSearchService.Sort;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 검색은 DB에서, 자동완성은 Java에서 상품을 고른다. 두 결과가 갈라지지 않는지 까다로운 값으로 비교한다. */
@SpringBootTest(properties = {"spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.data.redis.password=test-only-not-used", "management.health.redis.enabled=false"})
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class ProductSearchQueryRepositoryPostgresTest {

    // 이 이미지의 기본 정렬은 코드 포인트 순서와 같아서, 정렬 규칙이 빠져도 드러나도록 한국어 정렬로 만든다.
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withEnv("POSTGRES_INITDB_ARGS", "--locale-provider=icu --icu-locale=ko")
            .withUrlParam("currentSchema", "catalog");
    @Autowired JdbcTemplate jdbc;
    @Autowired ProductSearchQueryRepository queries;
    @Autowired SearchRepository repository;

    @BeforeEach
    void seed() {
        jdbc.execute("TRUNCATE catalog.product CASCADE");
        add("a", "서울 우유 1L", "서울우유", "3000", 1.0);
        add("B", "ＭＩＬＫ  100%\u3000우유", null, "2000", 5.0);
        add("가", "Milk_Tea", "ABC", "2000.00", 5.0);
        add("\uFF21", "milk!tea\\", "abc", "999.50", Double.NaN);
        add("\uD83C\uDF4E", "우유\u00A0\u2003\n식빵", "빵집", "-10", Double.POSITIVE_INFINITY);
        add("minus", "우유\u0085잼", "ÀÉ", "0", Double.NEGATIVE_INFINITY);
        add("nulls", " 우유 ", "", null, null);
        add("zero", "\u0130stanbul ΟΔΟΣ 우유", "Straße", "500", 0.0);
        add("long", "가".repeat(400) + "우유", "ㅎㅏㄴ", "1", -3.5);
        add("nfd", "\u1112\u1161\u11AB\u110B\u116E", "\u2460번 한우", "12345678901", 2.0);
        add("deleted", "삭제된 우유", "abc", "1", 9.0);
        jdbc.update("UPDATE catalog.product SET deleted_at = now() WHERE product_id = 'deleted'");
        jdbc.update("""
                UPDATE catalog.product SET category_path = '["식품", {"b": 1, "a":  2}]', image_url = 'image', is_sold_out = true,
                    list_price_krw = 4000, source_average_rating = 4.50, source_review_count = 7, source_revision = 3,
                    mode_scope = 'COOK' WHERE product_id = 'a'
                """);
        jdbc.update("""
                INSERT INTO catalog.product_allergen VALUES ('MILK','MAY_CONTAIN','a','VERIFIED',NULL),
                    ('MILK','CONTAINS','a','VERIFIED',NULL), ('EGG','CONTAINS','a','UNVERIFIED',NULL),
                    ('SOY','CONTAINS','deleted','VERIFIED',NULL), ('SOY','CONTAINS','nfd','VERIFIED',NULL)
                """);
    }

    private void add(String id, String name, String brand, String price, Double popularity) {
        jdbc.update("""
                INSERT INTO catalog.product (product_id, name, brand, price_krw, popularity_score, catalog_version)
                VALUES (?, ?, ?, ?::numeric, ?, 'c1')
                """, id, name, brand, price, popularity);
    }

    @ParameterizedTest
    @EnumSource(Sort.class)
    void sameResultAndOrderAsJavaRules(Sort sort) {
        for (String display : List.of("우유", "milk", "ＭＩＬＫ 100%", "%", "_", "!", "\\", "!t", "우유 식빵", "우유 잼", "abc",
                "àé", "istanbul", "\u0130stanbul", "οδος", "οδοσ", "STRASSE", "straße", "한우", "1번", "ㅎㅏㄴ", "가가", "'", "?", "없음")) {
            String keyword = SearchText.keyword(display);
            List<SearchProduct> expected = repository.products().stream()
                    .filter(p -> SearchText.normalize(p.name()).contains(keyword)
                            || SearchText.normalize(p.brand()).contains(keyword))
                    .sorted(ProductSearchService.comparator(sort)).toList();
            assertThat(queries.search(keyword, sort)).as("%s %s", display, sort).isEqualTo(expected);
        }
    }

    @Test
    void searchActuallyFindsNormalizedText() {
        assertThat(queries.search("milk 100% 우유", Sort.POPULAR)).extracting(SearchProduct::productId).containsExactly("B");
        assertThat(queries.search("우유 식빵", Sort.POPULAR)).extracting(SearchProduct::productId)
                .containsExactly("\uD83C\uDF4E");
        assertThat(queries.search("우유", Sort.PRICE_ASC)).extracting(SearchProduct::productId)
                .containsExactly("minus", "long", "zero", "B", "a", "nulls", "\uD83C\uDF4E");
    }

    @Test
    void reviewedProductNeedsEveryAllergenVerifiedAndKnown() {
        List<String> codes = List.of("MILK", "EGG", "SOY");
        assertThat(queries.existsReviewed(codes)).isTrue(); // nfd
        jdbc.update("UPDATE catalog.product SET deleted_at = now() WHERE product_id = 'nfd'");
        // 'a'는 우유 정보가 검수됐어도 계란 정보가 검수되지 않았다.
        assertThat(queries.existsReviewed(codes)).isFalse();
        jdbc.update("UPDATE catalog.product_allergen SET verification_status = 'VERIFIED' WHERE product_id = 'a'");
        assertThat(queries.existsReviewed(codes)).isTrue();
        assertThat(queries.existsReviewed(List.of("MILK"))).isFalse();
    }
}

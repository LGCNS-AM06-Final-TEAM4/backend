package com.yorijori.catalog.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 상품 검색용 읽기 전용 엔티티. 검색에 쓰는 열만 둡니다. */
@Entity
@Immutable
@Table(name = "product")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ProductEntity {

    @Id
    @Column(name = "product_id", length = 64)
    private String productId;

    @Column(name = "name", nullable = false, columnDefinition = "text")
    private String name;

    @Column(name = "brand")
    private String brand;

    @Column(name = "image_url", columnDefinition = "text")
    private String imageUrl;

    @Column(name = "list_price_krw", precision = 14, scale = 2)
    private BigDecimal listPriceKrw;

    @Column(name = "price_krw", precision = 14, scale = 2)
    private BigDecimal priceKrw;

    @Column(name = "is_sold_out")
    private Boolean soldOut;

    @Column(name = "source_average_rating", precision = 4, scale = 2)
    private BigDecimal rating;

    @Column(name = "source_review_count")
    private Long reviewCount;

    @Column(name = "popularity_score")
    private Double popularityScore;

    @Column(name = "category_id", length = 64)
    private String categoryId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "category_path")
    private String categoryPath;

    @Column(name = "mode_scope", nullable = false, length = 20)
    private String modeScope;

    @Column(name = "semantic_id", length = 30)
    private String semanticId;

    @Column(name = "catalog_version", nullable = false, length = 100)
    private String catalogVersion;

    @Column(name = "source_revision", nullable = false)
    private long sourceRevision;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    @OneToMany
    @JoinColumn(name = "product_id", insertable = false, updatable = false)
    private List<ProductAllergenEntity> allergens = new ArrayList<>();
}

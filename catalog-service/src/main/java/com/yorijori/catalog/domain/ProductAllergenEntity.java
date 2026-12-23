package com.yorijori.catalog.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

/** 상품 검색용 읽기 전용 엔티티. */
@Entity
@Immutable
@IdClass(ProductAllergenEntity.Key.class)
@Table(name = "product_allergen")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ProductAllergenEntity {

    @Id
    @Column(name = "allergen_code", length = 64)
    private String allergenCode;

    @Id
    @Column(name = "relation_type", length = 20)
    private String relationType;

    @Id
    @Column(name = "product_id", length = 64)
    private String productId;

    @Column(name = "verification_status", nullable = false, length = 30)
    private String verificationStatus;

    public record Key(String allergenCode, String relationType, String productId) implements Serializable {}
}

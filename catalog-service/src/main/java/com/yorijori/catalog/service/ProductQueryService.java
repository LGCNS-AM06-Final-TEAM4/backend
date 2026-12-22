package com.yorijori.catalog.service;

import com.yorijori.catalog.config.ProductVisibility;
import com.yorijori.catalog.domain.Product;
import com.yorijori.catalog.domain.ProductPrice;
import com.yorijori.catalog.domain.SaleStatus;
import com.yorijori.catalog.dto.ProductDetailResponse;
import com.yorijori.catalog.exception.ProductErrorCode;
import com.yorijori.catalog.repository.ProductQueryRepository;
import com.yorijori.common.exception.BusinessException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProductQueryService {

    private final ProductQueryRepository repository;
    private final ProductVisibility visibility;

    // 상품, 이미지, 옵션을 같은 PostgreSQL 스냅샷에서 읽어 변경 전후 값이 섞이지 않게 한다.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProductDetailResponse detail(String productId) {
        Product product = repository.findProduct(productId)
                .filter(visibility::isPublic)
                .orElseThrow(() -> new BusinessException(ProductErrorCode.PRODUCT_NOT_FOUND));

        var gallery = new LinkedHashSet<String>();
        var details = new ArrayList<String>();
        if (product.imageUrl() != null && !product.imageUrl().isBlank()) {
            gallery.add(product.imageUrl());
        }
        for (Product.Image image : repository.findImages(productId)) {
            if (image.imageUrl().isBlank()) {
                continue;
            }
            if ("GALLERY".equals(image.imageKind())) {
                gallery.add(image.imageUrl());
            } else if ("DETAIL".equals(image.imageKind())) {
                details.add(image.imageUrl());
            }
        }

        var price = ProductPrice.from(product.listPriceKrw(), product.priceKrw());
        var status = SaleStatus.from(product.isSoldOut());
        var options = repository.findOptions(productId).stream()
                .map(option -> new ProductDetailResponse.Option(option.skuId(), option.optionName(),
                        ProductPrice.won(option.priceKrw()), status.optionStatus(option.saleStatus())))
                .toList();

        return new ProductDetailResponse(
                product.productId(), product.brand(), product.name(), product.description(), List.copyOf(gallery),
                price.listPrice(), price.salePrice(), price.discountRate(), product.descriptionText(),
                product.ingredientsText(), product.allergensText(), product.storageText(), List.copyOf(details),
                options, status, product.isSoldOut(), product.sourceAverageRating(), product.sourceReviewCount());
    }
}

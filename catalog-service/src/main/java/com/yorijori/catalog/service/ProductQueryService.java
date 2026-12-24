package com.yorijori.catalog.service;

import com.yorijori.catalog.domain.Product;
import com.yorijori.catalog.domain.ProductPrice;
import com.yorijori.catalog.domain.SaleStatus;
import com.yorijori.catalog.dto.ProductDetailResponse;
import com.yorijori.catalog.dto.ProductReviewsResponse;
import com.yorijori.catalog.exception.ProductErrorCode;
import com.yorijori.catalog.repository.ProductQueryRepository;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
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

    // 상품, 이미지, 옵션을 같은 PostgreSQL 스냅샷에서 읽어 변경 전후 값이 섞이지 않게 한다.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProductDetailResponse detail(String productId) {
        Product product = repository.findProduct(productId)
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

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProductReviewsResponse reviews(String productId, int size, String cursor) {
        if (size < 1 || size > 100) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        String after = cursor == null ? "" : decodeCursor(productId, cursor);
        Product product = repository.findProduct(productId)
                .orElseThrow(() -> new BusinessException(ProductErrorCode.PRODUCT_NOT_FOUND));

        // 한 건 더 읽어 다음 페이지가 있는지 확인한다.
        var found = repository.findReviews(productId, after, size + 1);
        boolean hasNext = found.size() > size;
        var items = hasNext ? found.subList(0, size) : found;
        return new ProductReviewsResponse(product.sourceAverageRating(), product.sourceReviewCount(), items,
                hasNext ? encodeCursor(productId, items.get(items.size() - 1).reviewId()) : null, hasNext);
    }

    /** 다른 상품에 쓰면 리뷰를 건너뛰므로 상품 ID를 함께 넣는다. */
    private static String encodeCursor(String productId, String reviewId) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((productId + "\n" + reviewId).getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeCursor(String productId, String cursor) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String prefix = productId + "\n";
            if (decoded.startsWith(prefix)) {
                String reviewId = decoded.substring(prefix.length());
                // 깨진 바이트는 디코딩할 때 바뀌므로 다시 만들어 비교한다. PostgreSQL 문자열에는 NUL을 넣을 수 없다.
                if (encodeCursor(productId, reviewId).equals(cursor) && reviewId.indexOf('\0') < 0) {
                    return reviewId;
                }
            }
        } catch (IllegalArgumentException ignored) {
            // 아래에서 같은 오류로 답한다.
        }
        throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
    }
}

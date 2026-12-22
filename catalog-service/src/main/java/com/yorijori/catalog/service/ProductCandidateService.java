package com.yorijori.catalog.service;

import com.yorijori.catalog.config.SearchProperties;
import com.yorijori.catalog.domain.ProductPrice;
import com.yorijori.catalog.domain.SaleStatus;
import com.yorijori.catalog.domain.SearchProduct;
import com.yorijori.catalog.domain.SearchText;
import com.yorijori.catalog.dto.CandidateResponse;
import com.yorijori.catalog.exception.SearchErrorCode;
import com.yorijori.catalog.repository.ProductQueryRepository;
import com.yorijori.catalog.repository.SearchRepository;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class ProductCandidateService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final SearchRepository repository;
    private final ProductQueryRepository detailRepository;
    private final SearchProperties properties;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CandidateResponse candidates(String keyword, String ingredient, String categoryId, boolean excludeSoldOut,
            ProductSearchService.Sort sort, int size) {
        String key = keyword == null ? null : SearchText.keyword(keyword);
        String material = ingredient == null ? null : SearchText.keyword(ingredient);
        if ((key == null && material == null && categoryId == null) || (categoryId != null &&
                (categoryId.isBlank() || categoryId.length() > 64)) || size < 1 || size > 100
                || sort == ProductSearchService.Sort.PRICE_DESC) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        String dictionary = properties.ingredientDictionaryVersion();
        boolean dictionaryReady = repository.publishedDictionary(dictionary);
        Set<String> materialProducts = null;
        if (material != null) {
            if (!properties.ingredientDataReady() || !dictionaryReady) {
                throw new BusinessException(SearchErrorCode.INGREDIENT_DATA_NOT_READY);
            }
            materialProducts = Set.copyOf(repository.ingredientProducts(material, dictionary));
        }
        final Set<String> included = materialProducts;
        final String version = dictionaryReady ? dictionary : null;
        List<CandidateResponse.Item> items = repository.products().stream()
                .filter(p -> key == null || SearchText.normalize(p.name()).contains(key) || SearchText.normalize(p.brand()).contains(key))
                .filter(p -> included == null || included.contains(p.productId()))
                .filter(p -> categoryId == null || categoryId.equals(p.categoryId()))
                .filter(p -> p.soldOut() != null && (!excludeSoldOut || !p.soldOut()) && ProductPrice.won(p.priceKrw()) != null)
                .sorted(ProductSearchService.comparator(sort)).limit(size)
                .map(p -> item(p, version)).toList();
        return new CandidateResponse(items);
    }

    private CandidateResponse.Item item(SearchProduct p, String dictionary) {
        LinkedHashSet<String> images = new LinkedHashSet<>();
        if (ProductSearchService.blankToNull(p.imageUrl()) != null) { images.add(p.imageUrl()); }
        detailRepository.findImages(p.productId()).stream().filter(i -> "GALLERY".equals(i.imageKind())
                && ProductSearchService.blankToNull(i.imageUrl()) != null).forEach(i -> images.add(i.imageUrl()));
        ProductPrice price = ProductPrice.from(p.listPriceKrw(), p.priceKrw());
        List<String> path = p.categoryPath() == null ? List.of() : JSON.readValue(p.categoryPath(), new TypeReference<List<String>>() {});
        return new CandidateResponse.Item(p.productId(), p.name(), p.brand(), List.copyOf(images), null,
                price.listPrice(), price.salePrice(), price.discountRate(), p.rating(), p.reviewCount(),
                p.popularityScore() != null && Double.isFinite(p.popularityScore()) ? p.popularityScore() : null,
                SaleStatus.from(p.soldOut()), p.soldOut(), p.categoryId(), path, p.modeScope(), p.semanticId(), p.allergens(),
                dictionary == null || !properties.ingredientDataReady() ? List.of() : repository.ingredients(p.productId(), dictionary),
                dictionary == null ? List.of() : repository.attributes(p.productId(), dictionary), dictionary,
                p.catalogVersion(), Long.toString(p.sourceRevision()));
    }
}

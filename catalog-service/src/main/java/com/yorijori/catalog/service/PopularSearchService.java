package com.yorijori.catalog.service;

import com.yorijori.catalog.client.SearchSafetyProvider;
import com.yorijori.catalog.client.SearchSafetyProvider.Context;
import com.yorijori.catalog.domain.SearchProduct;
import com.yorijori.catalog.dto.PopularSearchResponse;
import com.yorijori.catalog.dto.PopularSearchResponse.Item;
import com.yorijori.catalog.dto.SearchSelectionRequest;
import com.yorijori.catalog.exception.SearchErrorCode;
import com.yorijori.catalog.repository.PopularSearchRepository;
import com.yorijori.catalog.repository.PopularSearchRepository.Candidate;
import com.yorijori.catalog.repository.ProductSearchQueryRepository;
import com.yorijori.catalog.repository.SearchRepository;
import com.yorijori.catalog.repository.SearchRepository.Account;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** 검색에서 고른 상품을 시간별로 세고, 정각마다 직전 24시간의 상위 상품을 낸다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class PopularSearchService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration WINDOW = Duration.ofHours(24);
    private static final int MAX_RANK = 5;

    private final PopularSearchRepository repository;
    private final SearchRepository accounts;
    private final ProductSearchQueryRepository products;
    private final ProductSearchService search;
    private final SearchSafetyProvider safety;
    private final SearchTokens tokens;
    private final Clock clock;

    @Transactional
    public void select(String user, SearchSelectionRequest request) {
        SearchTokens.Selection proof = proof(request.selectionToken());
        if (!user.equals(proof.userId()) || !request.queryId().equals(proof.queryId())
                || !request.source().name().equals(proof.source())
                || !proof.productIds().contains(request.productId())) {
            throw new BusinessException(CommonErrorCode.FORBIDDEN);
        }
        Account account = accounts.lockAccount(user);
        if (!account.lifecycleKey().equals(proof.lifecycleKey())) { throw new BusinessException(CommonErrorCode.FORBIDDEN); }
        accounts.executionById(account, proof.source(), proof.queryId());
        Instant now = clock.instant();
        if (repository.insertSelection(proof.queryId(), request.productId(), now)) {
            repository.increaseCount(hour(now), request.productId());
        }
    }

    private SearchTokens.Selection proof(String token) {
        try {
            return tokens.selection(token);
        } catch (BusinessException e) {
            // 읽을 수 없거나 서명이 다른 토큰은 입력 형식 오류가 아니라 증명 실패다.
            throw e.getErrorCode() == CommonErrorCode.VALIDATION_ERROR ? new BusinessException(CommonErrorCode.FORBIDDEN) : e;
        }
    }

    public PopularSearchResponse popular(String user) {
        try {
            accounts.hasActiveSearchState(user); // 탈퇴한 계정이면 여기서 막힌다.
            Context context = safety.current(user);
            search.validateContext(context);
            Instant windowEnd = hour(clock.instant());
            List<Item> published = List.of(JSON.readValue(publication(windowEnd)
                    .orElseThrow(() -> new BusinessException(SearchErrorCode.POPULAR_SEARCH_NOT_READY)), Item[].class));
            // 순위를 낸 뒤 삭제된 상품과 알레르기 상품은 빼되 순위 번호는 그대로 둔다.
            Set<String> visible = search.filterSafe(products.findByIds(published.stream().map(Item::productId).toList()), context)
                    .stream().map(SearchProduct::productId).collect(Collectors.toSet());
            return new PopularSearchResponse(windowEnd,
                    published.stream().filter(item -> visible.contains(item.productId())).toList());
        } catch (DataAccessException | JacksonException e) {
            log.error("인기 검색 상품을 조회하지 못했습니다", e);
            throw new BusinessException(SearchErrorCode.POPULAR_SEARCH_NOT_READY);
        }
    }

    // 정각이 지나고 예약 작업이 돌기 전에 온 요청도 새 순위를 받게 한다. 이전 시간의 순위로 대신하지 않는다.
    private Optional<String> publication(Instant windowEnd) {
        return repository.publication(windowEnd).or(() -> {
            publish(windowEnd);
            return repository.publication(windowEnd);
        });
    }

    /** 지난 정각의 순위가 아직 없으면 만든다. 여러 번 불러도 결과는 같다. */
    public void publish() { publish(hour(clock.instant())); }

    private void publish(Instant windowEnd) {
        Instant windowStart = windowEnd.minus(WINDOW);
        if (repository.publication(windowEnd).isPresent() || !repository.collectingSince(windowStart)) { return; }
        List<Item> items = new ArrayList<>();
        for (Candidate product : repository.topSelected(windowStart, windowEnd, MAX_RANK)) {
            items.add(new Item(items.size() + 1, product.productId(), product.name(),
                    ProductSearchService.blankToNull(product.imageUrl())));
        }
        if (repository.insertPublication(windowEnd, JSON.writeValueAsString(items))) {
            log.info("인기 검색 상품 순위 저장: windowEnd={}, 상품 {}개", windowEnd, items.size());
        }
    }

    public void deleteExpiredExecutions() { repository.deleteExpiredExecutions(clock.instant()); }

    // 한국 시각과 UTC의 차이는 9시간이라 정각이 같다.
    private static Instant hour(Instant time) { return time.truncatedTo(ChronoUnit.HOURS); }
}

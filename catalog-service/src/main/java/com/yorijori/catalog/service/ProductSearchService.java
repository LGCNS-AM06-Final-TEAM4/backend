package com.yorijori.catalog.service;

import com.yorijori.catalog.client.SearchSafetyProvider;
import com.yorijori.catalog.client.SearchSafetyProvider.Context;
import com.yorijori.catalog.config.SearchProperties;
import com.yorijori.catalog.domain.ProductPrice;
import com.yorijori.catalog.domain.SearchProduct;
import com.yorijori.catalog.domain.SearchText;
import com.yorijori.catalog.dto.AutocompleteResponse;
import com.yorijori.catalog.dto.RecentKeywordsResponse;
import com.yorijori.catalog.dto.SearchResponse;
import com.yorijori.catalog.exception.SearchErrorCode;
import com.yorijori.catalog.repository.ProductSearchQueryRepository;
import com.yorijori.catalog.repository.SearchRepository;
import com.yorijori.catalog.repository.SearchRepository.Account;
import com.yorijori.catalog.repository.SearchRepository.Execution;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BiFunction;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class ProductSearchService {
    private final SearchRepository repository;
    private final ProductSearchQueryRepository searchQueries;
    private final SearchSafetyProvider safety;
    private final SearchProperties properties;
    private final SearchTokens tokens;
    private final Clock clock;
    private final PlatformTransactionManager transactionManager;

    public enum Sort { POPULAR, PRICE_ASC, PRICE_DESC }

    public record History(String etag, RecentKeywordsResponse body) {}

    public History recentKeywords(String user) {
        try {
            return new TransactionTemplate(transactionManager).execute(status -> {
                Account account = repository.ensureSearchState(user);
                return new History(tokens.historyTag(account), new RecentKeywordsResponse(repository.recentKeywords(user)));
            });
        } catch (DataAccessException | TransactionException e) {
            throw new BusinessException(SearchErrorCode.SEARCH_HISTORY_NOT_READY);
        }
    }

    public void deleteKeyword(String user, String display, String version, UUID id) {
        if (version == null) { throw new BusinessException(SearchErrorCode.PRECONDITION_REQUIRED); }
        if (id == null || !version.matches("\"[\\x21\\x23-\\x7E]*\"")) { invalid(); }
        String keyword = SearchText.keyword(display);
        String hash = tokens.fingerprint(List.of("RECENT_DELETE", keyword, version));
        String result;
        try {
            result = new TransactionTemplate(transactionManager).execute(status -> {
                Account account = repository.lockForDelete(user);
                var receipt = repository.receipt(account, id);
                if (receipt != null) {
                    if (!"RECENT_DELETE".equals(receipt.commandType()) || !hash.equals(receipt.requestHash())) {
                        throw new BusinessException(SearchErrorCode.COMMAND_PAYLOAD_MISMATCH);
                    }
                    return receipt.resultCode();
                }
                String code = "DELETED";
                if (!tokens.historyTag(account).equals(version)) {
                    code = SearchErrorCode.VERSION_CONFLICT.name();
                } else if (!repository.deleteKeyword(user, keyword)) {
                    code = SearchErrorCode.KEYWORD_NOT_FOUND.name();
                }
                repository.completeCommand(account, id, "RECENT_DELETE", hash, code);
                return code;
            });
        } catch (DataAccessException | TransactionException e) {
            throw new BusinessException(SearchErrorCode.SAVE_RESULT_UNKNOWN);
        }
        // 확정된 404·409 결과도 커밋한 뒤 응답해야 재시도에서 같은 결과를 돌려준다.
        if (!"DELETED".equals(result)) { throw new BusinessException(SearchErrorCode.valueOf(result)); }
    }

    public SearchResponse search(String user, String display, Sort sort, int size, String cursorValue,
            UUID request, String recentVersion) {
        String keyword = SearchText.keyword(display);
        validateSize(size);
        if (recentVersion != null && request == null) { invalid(); }
        return withSafety(user, (account, context) ->
                page(account, context, display, keyword, sort, size, cursorValue, request, recentVersion));
    }

    private SearchResponse page(Account account, Context context, String display, String keyword, Sort sort,
            int size, String cursorValue, UUID request, String recentVersion) {
        String user = account.userId();
        List<SearchProduct> matches = searchMatches(keyword, context, sort);
        String hash = tokens.fingerprint(List.of("RESULTS", keyword, sort.name(), size));
        String snapshot = tokens.fingerprint(List.of(context, matches));
        Execution execution;
        int offset = 0;
        boolean eligible = request != null && request.version() == 7;
        if (cursorValue != null) {
            SearchTokens.Cursor cursor = tokens.cursor(cursorValue);
            if (!Objects.equals(cursor.userId(), user) || !Objects.equals(cursor.lifecycleKey(), account.lifecycleKey())
                    || !hash.equals(cursor.requestHash()) || !snapshot.equals(cursor.snapshotHash()) || size != cursor.size()) {
                throw new BusinessException(SearchErrorCode.STALE_CURSOR);
            }
            if (clock.instant().getEpochSecond() >= cursor.expiresAt()) { expired(); }
            if (cursor.offset() < 1 || cursor.offset() > matches.size()) { invalid(); }
            execution = repository.executionById(account, "RESULTS", cursor.queryId());
            if (!hash.equals(execution.fingerprint())) { throw new BusinessException(SearchErrorCode.STALE_CURSOR); }
            if (request != null) {
                Execution original = repository.findExecution(account, "RESULTS", request);
                if (original == null || !original.queryId().equals(execution.queryId())) {
                    throw new BusinessException(SearchErrorCode.COMMAND_PAYLOAD_MISMATCH);
                }
            }
            offset = cursor.offset();
            eligible = cursor.selectionEligible();
        } else {
            boolean firstExecution = request == null || repository.findExecution(account, "RESULTS", request) == null;
            execution = execute(account, "RESULTS", request, hash);
            recordHistory(account, request, recentVersion, display, keyword, sort, size, firstExecution);
        }
        checkTime(execution);
        int end = Math.min(matches.size(), offset + size);
        List<SearchProduct> page = matches.subList(offset, end);
        String next = end < matches.size() ? tokens.cursor(new SearchTokens.Cursor(user, account.lifecycleKey(),
                execution.queryId(), hash, snapshot, end, size, eligible, tokenExpiry(execution))) : null;
        String selection = eligible ? selection(account, "RESULTS", execution, page) : null;
        return new SearchResponse(matches.size(), page.stream().map(ProductSearchService::item).toList(), next,
                next != null, eligible ? execution.queryId() : null, selection);
    }

    public AutocompleteResponse autocomplete(String user, String display, UUID request) {
        String keyword = SearchText.keyword(display);
        return withSafety(user, (account, context) -> suggestions(account, context, keyword, request));
    }

    private AutocompleteResponse suggestions(Account account, Context context, String keyword, UUID request) {
        List<SearchProduct> matches = matches(keyword, context, Sort.POPULAR);
        Map<String, String> suggestions = new TreeMap<>(SearchText::compareIds);
        for (SearchProduct product : matches) {
            addSuggestion(suggestions, product.name(), keyword);
            addSuggestion(suggestions, product.brand(), keyword);
        }
        int keywordCount = Math.min(suggestions.size(), 5);
        int productCount = Math.min(matches.size(), 10 - keywordCount);
        keywordCount = Math.min(suggestions.size(), 10 - productCount);
        List<SearchProduct> products = matches.subList(0, productCount);
        // 요청 ID가 없는 입력에는 페이지·재시도·선택 집계에 쓸 실행이 필요 없다.
        Execution execution = request == null ? null : execute(account, "AUTOCOMPLETE", request,
                tokens.fingerprint(List.of("AUTOCOMPLETE", keyword)));
        boolean eligible = request != null && request.version() == 7;
        return new AutocompleteResponse(suggestions.values().stream().limit(keywordCount).toList(),
                products.stream().map(p -> new AutocompleteResponse.Product(p.productId(), p.name(),
                        blankToNull(p.imageUrl()),
                        ProductPrice.won(p.listPriceKrw()), ProductPrice.won(p.priceKrw()))).toList(),
                eligible ? execution.queryId() : null,
                eligible ? selection(account, "AUTOCOMPLETE", execution, products) : null);
    }

    private <T> T withSafety(String user, BiFunction<Account, Context, T> action) {
        // 원격 응답을 기다리는 동안 커넥션과 계정 잠금을 점유하지 않는다.
        if (!repository.hasActiveSearchState(user)) { repository.ensureSearchState(user); }
        Context context = safety.current(user);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return transaction.execute(status -> {
            Account account = repository.lockAccount(user);
            validateContext(context);
            return action.apply(account, context);
        });
    }

    private void validateContext(Context context) {
        if (context == null || context.allergenCodes() == null || context.customAllergens() == null
                || !context.customAllergens().isEmpty() || context.constraintVersion() == null
                || !context.constraintVersion().matches("0|[1-9][0-9]*")
                || context.dictionaryVersion() == null || context.dictionaryVersion().isBlank()
                || !context.dictionaryVersion().equals(properties.dictionaryVersion())
                || !repository.publishedDictionary(context.dictionaryVersion())
                || context.allergenCodes().stream().anyMatch(c -> c == null || !properties.allergenCodes().contains(c))
                || context.allergenCodes().stream().distinct().count() != context.allergenCodes().size()) {
            throw new BusinessException(SearchErrorCode.SAFETY_CONTEXT_NOT_READY);
        }
    }

    /** 검색용. 검색어와 정렬은 DB에서, 알레르기는 여기서 거른다. */
    private List<SearchProduct> searchMatches(String keyword, Context context, Sort sort) {
        Set<SearchProperties.SafetyApproval> approvals = Set.copyOf(properties.safetyApprovals());
        List<SearchProduct> products = searchQueries.search(keyword, sort);
        // 검색된 상품에 검수 자료가 없으면 다른 상품에는 있는지 확인한다. 하나도 없으면 0건으로 확정할 수 없다.
        if (!context.allergenCodes().isEmpty() && products.stream().noneMatch(p -> reviewed(p, context, approvals))
                && !hasReviewedProduct(context, approvals)) {
            throw new BusinessException(SearchErrorCode.SAFETY_CONTEXT_NOT_READY);
        }
        return products.stream().filter(p -> safe(p, context, approvals)).toList();
    }

    private boolean hasReviewedProduct(Context context, Set<SearchProperties.SafetyApproval> approvals) {
        List<String> ids = approvals.stream().filter(a -> context.dictionaryVersion().equals(a.dictionaryVersion()))
                .map(SearchProperties.SafetyApproval::productId).distinct().toList();
        // 검수 자료는 상품 수만큼 많을 수 있어 나눠서 찾고, 하나라도 나오면 멈춘다.
        for (int from = 0; from < ids.size(); from += 1000) {
            if (searchQueries.findByIds(ids.subList(from, Math.min(from + 1000, ids.size()))).stream()
                    .anyMatch(p -> reviewed(p, context, approvals))) {
                return true;
            }
        }
        return false;
    }

    /** 자동완성용. 이름과 브랜드에서 추천어도 뽑아야 해서 Java에서 거른다. 규칙은 searchMatches와 같아야 한다. */
    private List<SearchProduct> matches(String keyword, Context context, Sort sort) {
        Set<SearchProperties.SafetyApproval> approvals = Set.copyOf(properties.safetyApprovals());
        List<SearchProduct> products = repository.products();
        // 현행 사전·상품 판과 맞는 검수 자료가 하나도 없으면 정상적인 검색 0건을 확정할 수 없다.
        if (!context.allergenCodes().isEmpty() && (approvals.isEmpty()
                || products.stream().noneMatch(p -> reviewed(p, context, approvals)))) {
            throw new BusinessException(SearchErrorCode.SAFETY_CONTEXT_NOT_READY);
        }
        return products.stream().filter(p -> SearchText.normalize(p.name()).contains(keyword)
                        || SearchText.normalize(p.brand()).contains(keyword))
                .filter(p -> safe(p, context, approvals)).sorted(comparator(sort)).toList();
    }

    private boolean safe(SearchProduct product, Context context, Set<SearchProperties.SafetyApproval> approvals) {
        if (context.allergenCodes().isEmpty()) { return true; }
        return reviewed(product, context, approvals) && product.allergens().stream()
                .noneMatch(a -> context.allergenCodes().contains(a.allergenCode()));
    }

    private boolean reviewed(SearchProduct product, Context context, Set<SearchProperties.SafetyApproval> approvals) {
        boolean approved = approvals.contains(new SearchProperties.SafetyApproval(product.productId(),
                product.catalogVersion(), product.sourceRevision(), context.dictionaryVersion()));
        return approved && product.allergens().stream().allMatch(a -> "VERIFIED".equals(a.verificationStatus())
                && properties.allergenCodes().contains(a.allergenCode())
                && ("CONTAINS".equals(a.relationType()) || "MAY_CONTAIN".equals(a.relationType())));
    }

    public static Comparator<SearchProduct> comparator(Sort sort) {
        Comparator<SearchProduct> comparator;
        if (sort == Sort.POPULAR) {
            comparator = Comparator.comparing(p -> p.popularityScore() != null && Double.isFinite(p.popularityScore())
                    ? p.popularityScore() : null, Comparator.nullsLast(Comparator.reverseOrder()));
        } else {
            Comparator<Long> priceOrder = sort == Sort.PRICE_ASC ? Comparator.naturalOrder() : Comparator.reverseOrder();
            comparator = Comparator.comparing(p -> ProductPrice.won(p.priceKrw()), Comparator.nullsLast(priceOrder));
        }
        return comparator.thenComparing(SearchProduct::productId, SearchText::compareIds);
    }

    private Execution execute(Account account, String source, UUID request, String hash) {
        UUID id = request == null ? UUID.randomUUID() : request;
        Execution existing = repository.findExecution(account, source, id);
        if (existing != null) {
            if (!hash.equals(existing.fingerprint())) { throw new BusinessException(SearchErrorCode.COMMAND_PAYLOAD_MISMATCH); }
            checkTime(existing);
            return existing;
        }
        Instant now = clock.instant();
        if (request != null && request.version() == 7) {
            Instant clientTime = Instant.ofEpochMilli(request.getMostSignificantBits() >>> 16);
            if (Duration.between(clientTime, now).abs().compareTo(Duration.ofMinutes(5)) > 0) { invalid(); }
        }
        Execution created = new Execution(UUID.randomUUID(), hash, now, now.plus(Duration.ofHours(24)));
        repository.createExecution(account, source, id, created);
        return created;
    }

    private void recordHistory(Account account, UUID request, String version, String display, String keyword,
            Sort sort, int size, boolean firstExecution) {
        if (version == null) { return; }
        String receiptHash = tokens.fingerprint(List.of("RECENT_RECORD", keyword, display, sort.name(), size, version));
        SearchRepository.Receipt receipt = repository.receipt(account, request);
        if (receipt != null) {
            if (!"RECENT_RECORD".equals(receipt.commandType()) || !receiptHash.equals(receipt.requestHash())) {
                throw new BusinessException(SearchErrorCode.COMMAND_PAYLOAD_MISMATCH);
            }
            return;
        }
        // 이력 조건 없이 접수됐던 실행에 나중에 태그를 붙여도 재기록하지 않는다.
        if (!firstExecution) { return; }
        if (!tokens.historyTag(account).equals(version)) { throw new BusinessException(SearchErrorCode.VERSION_CONFLICT); }
        repository.recordHistory(account, request, receiptHash, keyword, display, clock.instant());
    }

    private String selection(Account account, String source, Execution execution, List<SearchProduct> products) {
        return tokens.selection(new SearchTokens.Selection(account.userId(), account.lifecycleKey(), source,
                execution.queryId(), products.stream().map(SearchProduct::productId).toList(),
                execution.issuedAt().getEpochSecond(), tokenExpiry(execution)));
    }

    private void checkTime(Execution execution) {
        if (!clock.instant().isBefore(execution.expiresAt()) || clock.instant().getEpochSecond() >= tokenExpiry(execution)) { expired(); }
    }
    private static long tokenExpiry(Execution execution) { return execution.issuedAt().plus(Duration.ofMinutes(30)).getEpochSecond(); }
    private static void addSuggestion(Map<String, String> suggestions, String text, String keyword) {
        String key = SearchText.normalize(text);
        if (!key.isEmpty() && key.contains(keyword)) { suggestions.merge(key, text, (a, b) -> SearchText.compareIds(a, b) <= 0 ? a : b); }
    }
    public static SearchResponse.Item item(SearchProduct p) {
        ProductPrice price = ProductPrice.from(p.listPriceKrw(), p.priceKrw());
        return new SearchResponse.Item(p.productId(), p.name(), p.brand(), blankToNull(p.imageUrl()), price.listPrice(),
                price.salePrice(), price.discountRate(), p.rating(), p.reviewCount(), p.soldOut());
    }
    public static String blankToNull(String text) { return text == null || text.isBlank() ? null : text; }
    private static void validateSize(int size) { if (size < 1 || size > 100) { invalid(); } }
    private static void invalid() { throw new BusinessException(CommonErrorCode.VALIDATION_ERROR); }
    private static void expired() { throw new BusinessException(SearchErrorCode.SEARCH_QUERY_EXPIRED); }
}

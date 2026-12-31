package com.yorijori.catalog.service;

import com.yorijori.catalog.dto.ProductBatchResponse.Attribute;
import com.yorijori.catalog.dto.ProductBatchResponse.Item;
import com.yorijori.catalog.dto.ProductChangedPayload;
import com.yorijori.catalog.dto.ProductChangedPayload.ChangeType;
import com.yorijori.catalog.dto.ProductChangedPayload.Product;
import com.yorijori.catalog.repository.ProductBatchRepository;
import com.yorijori.catalog.repository.ProductChangeRepository;
import com.yorijori.catalog.repository.ProductChangeRepository.Source;
import com.yorijori.catalog.repository.ProductChangeRepository.State;
import com.yorijori.common.event.EventOutbox;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * 마지막으로 알린 내용과 지금 상품을 비교해 바뀐 상품만 상품 변경 이벤트(EVT-006)로 남긴다.
 * 상품 적재는 DB에 직접 넣는 별도 작업이라 적재할 때 이벤트를 남길 수 없다. 처음에는 알린 기록이 없어 모든 상품이 CREATED다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductChangePublisher {
    private static final String EVENT_TYPE = "ProductChanged";
    private static final int READ_SIZE = 500;
    /** 이벤트 하나에 담는 상품 수. 하나씩 보내면 전체 상품이 스트림 길이 제한(약 10,000건)을 넘어 앞부분이 잘린다. */
    private static final int EVENT_SIZE = 100;
    /** 받는 서비스의 category_leaf 길이. */
    private static final int CATEGORY_LEAF_MAX = 100;

    private final ProductChangeRepository changes;
    private final ProductBatchRepository products;
    private final EventOutbox outbox;
    private final JsonMapper json;

    /** @return 다른 서버가 같은 작업을 하고 있어 확인하지 못했으면 false */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public boolean publish() {
        if (!changes.tryLock()) {
            return false;
        }
        var states = changes.states();
        // 이벤트마다 catalogVersion이 하나라 버전별로 모은다.
        Map<String, List<Product>> changed = new TreeMap<>();
        List<State> updated = new ArrayList<>();
        Map<String, Long> revisions = new HashMap<>();
        var sources = changes.products();
        for (int from = 0; from < sources.size(); from += READ_SIZE) {
            compare(sources.subList(from, Math.min(from + READ_SIZE, sources.size())), states, changed, updated, revisions);
        }
        // compare가 지금 있는 상품을 빼고 남긴 것은 행이 사라진 상품이다.
        states.values().stream().filter(state -> state.contentSha256() != null)
                .forEach(state -> delete(state.productId(), state.catalogVersion(), state.sourceRevision() + 1,
                        changed, updated));
        // 추천판(API-CAT-I05)·사본(I01·I03)·홈 표시(I06)의 상품 판이 이벤트의 판과 같아야 받는 쪽이 서로 비교할 수 있다.
        updated.forEach(state -> revisions.put(state.productId(), state.sourceRevision()));
        if (!revisions.isEmpty()) {
            changes.raiseProductRevisions(revisions);
        }
        if (updated.isEmpty()) {
            return true;
        }
        changes.saveStates(updated);
        changed.forEach(this::append);
        if (!changed.isEmpty()) {
            log.info("상품 변경 이벤트를 남겼습니다. 상품 {}개", changed.values().stream().mapToInt(List::size).sum());
        }
        return true;
    }

    private void compare(List<Source> sources, Map<String, State> states, Map<String, List<Product>> changed,
            List<State> updated, Map<String, Long> revisions) {
        var items = products.findIncludingDeleted(sources.stream().map(Source::productId).toList());
        for (Source source : sources) {
            State state = states.remove(source.productId());
            // 적재 SQL은 판을 0으로 넣는다. 다시 적재해 작아진 판은 내용이 같아 알리지 않더라도 마지막으로 알린 판으로 되돌린다.
            if (state != null && source.sourceRevision() < state.sourceRevision()) {
                revisions.put(source.productId(), state.sourceRevision());
            }
            // 받는 쪽은 저장한 판보다 커야 반영한다.
            long revision = Math.max(source.sourceRevision(), state == null ? 0 : state.sourceRevision()) + 1;
            if (source.deleted()) {
                if (state == null || state.contentSha256() != null) {
                    delete(source.productId(), source.catalogVersion(), revision, changed, updated);
                }
                continue;
            }
            Product product = product(items.get(source.productId()), source);
            if (blank(product.name())) {
                log.warn("이름이 없는 상품은 상품 변경 이벤트로 알리지 않습니다. productId={}", source.productId());
                continue;
            }
            String hash = sha256(json.writeValueAsString(product));
            if (state != null && hash.equals(state.contentSha256())) {
                if (source.sourceRevision() > state.sourceRevision()) {
                    // 사람이 올린 판이다. 추천판으로 이미 나갈 수 있어 다시 적재해도 이보다 작아지지 않게 기억한다.
                    updated.add(new State(source.productId(), source.sourceRevision(), hash, source.catalogVersion()));
                }
                continue;
            }
            var type = state == null || state.contentSha256() == null ? ChangeType.CREATED : ChangeType.UPDATED;
            changed.computeIfAbsent(source.catalogVersion(), key -> new ArrayList<>()).add(product.with(type, revision));
            updated.add(new State(source.productId(), revision, hash, source.catalogVersion()));
        }
    }

    private static void delete(String productId, String catalogVersion, long revision, Map<String, List<Product>> changed,
            List<State> updated) {
        changed.computeIfAbsent(catalogVersion, key -> new ArrayList<>()).add(Product.deleted(productId, revision));
        updated.add(new State(productId, revision, null, catalogVersion));
    }

    /**
     * 상품 일괄 조회(API-CAT-I01)와 같은 값을 쓴다. 받는 쪽이 거부하는 값이 하나라도 있으면 함께 묶인 상품까지
     * 격리되므로 그런 값은 null로 보낸다. 변경 종류와 판은 비교에 쓰지 않아 비워 둔다.
     */
    private static Product product(Item item, Source source) {
        var path = item.categoryPath();
        String leaf = path.isEmpty() ? null : path.get(path.size() - 1);
        return new Product(item.productId(), null, 0, item.name(), item.brand(), source.department(), item.categoryId(),
                leaf == null || leaf.length() > CATEGORY_LEAF_MAX ? null : leaf,
                item.imageUrls().isEmpty() ? null : item.imageUrls().get(0), source.productUrl(), source.unit(),
                item.price(), item.discountPrice(), item.soldOut(), source.recommendable(), item.modeScope(),
                item.semanticId(), item.allergens(),
                item.reviewCount() == null || item.reviewCount() < 0 ? null : item.reviewCount(),
                item.rating() == null || item.rating().signum() < 0 ? null : item.rating(),
                item.attributes().stream().map(Attribute::attributeId).toList());
    }

    private void append(String catalogVersion, List<Product> changed) {
        String batchId = changes.batchId(catalogVersion).orElse(null);
        Instant now = Instant.now();
        for (int from = 0; from < changed.size(); from += EVENT_SIZE) {
            var part = changed.subList(from, Math.min(from + EVENT_SIZE, changed.size()));
            // 봉투의 aggregateId는 64자까지다. 받는 쪽은 상품마다 sourceRevision으로 순서를 가린다.
            String aggregateId = catalogVersion.substring(0, Math.min(catalogVersion.length(), 64));
            outbox.append(EVENT_TYPE, "Catalog", aggregateId, changes.nextEventRevision(), "1",
                    now.atOffset(ZoneOffset.UTC), new ProductChangedPayload(batchId, catalogVersion, part, now));
        }
    }

    /** 조합 서비스(Python)는 줄바꿈 없는 공백(U+00A0)만 있는 이름도 빈 이름으로 보고 거부한다. */
    private static boolean blank(String name) {
        return name.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c));
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}

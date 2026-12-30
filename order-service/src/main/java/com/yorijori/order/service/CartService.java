package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.client.CatalogClient;
import com.yorijori.order.client.CombinationClient;
import com.yorijori.order.client.CommunityClient;
import com.yorijori.order.client.Composition;
import com.yorijori.order.client.ProductInfo;
import com.yorijori.order.domain.Ids;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.dto.AddCartItemRequest;
import com.yorijori.order.dto.AddCartItemResponse;
import com.yorijori.order.dto.CartDto;
import com.yorijori.order.dto.CartView;
import com.yorijori.order.repository.CartRepository;
import com.yorijori.order.repository.OrderRepository;
import com.yorijori.order.repository.OutboxRepository;
import com.yorijori.order.repository.ProductSnapshotRepository;
import com.yorijori.order.repository.PurchasedCombinationRepository;
import com.yorijori.order.repository.SavedCombinationRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 장바구니 업무 순서 (팀 ERD 기준). 메서드는 API 번호 순서.
 *
 * 공통 규칙
 * - 다른 서비스(HTTP) 호출은 DB 트랜잭션 밖에서 먼저 하고, DB 작업만 tx.execute 안에서 짧게 한다.
 * - 장바구니를 바꾸는 작업은 ① lockCart(사용자 잠금) ② 작업 ③ bumpVersion 순서다.
 * - 요청·응답 모양은 팀 API 명세서 v1.0을 따른다. 체크박스 선택은 저장하지 않는다 (DB-35, CartSelection).
 * - 일반 상품도 cart_entry 하나로 감싼다 (entry_kind = PRODUCT).
 * - 소유권: entry.cart_id가 내 장바구니(cart_{userId})가 아니면 403, 없으면 404.
 * - 가격·품절은 볼 때마다 상품 서비스에 묻는다. product_snapshot·product_payload는 장애 대비용이다.
 */
@Service
public class CartService {

    private static final int MAX_QUANTITY = 99;
    private static final String PRODUCT = "PRODUCT";
    private static final String REORDER = "REORDER";
    private static final String PURCHASED_COMBINATION = "PURCHASED_COMBINATION";

    private final CatalogClient catalog;
    private final CombinationClient combinations;
    private final CommunityClient community;
    private final CartRepository repository;
    private final ProductSnapshotRepository snapshots;
    private final SavedCombinationRepository saved;
    private final PurchasedCombinationRepository purchased;
    private final OrderRepository orders;
    private final OutboxRepository outbox;
    private final ProductLookup products;
    private final CartSelection selection;
    private final TransactionTemplate tx;
    /** 조회용: version과 줄 목록을 같은 시점으로 읽는다. */
    private final TransactionTemplate readTx;

    public CartService(CatalogClient catalog, CombinationClient combinations, CommunityClient community,
                       CartRepository repository, ProductSnapshotRepository snapshots,
                       SavedCombinationRepository saved, PurchasedCombinationRepository purchased,
                       OrderRepository orders, OutboxRepository outbox,
                       ProductLookup products, CartSelection selection, TransactionTemplate tx,
                       PlatformTransactionManager txManager) {
        this.catalog = catalog;
        this.combinations = combinations;
        this.community = community;
        this.repository = repository;
        this.snapshots = snapshots;
        this.saved = saved;
        this.purchased = purchased;
        this.orders = orders;
        this.outbox = outbox;
        this.products = products;
        this.selection = selection;
        this.tx = tx;
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.readTx.setReadOnly(true);
    }

    /**
     * API-ORD-001 일반 상품 담기
     * ① 상품 서비스로 확인 (없으면 404, 품절이면 409, 장애·판매 상태·판매가 모름이면 503 PRODUCT_NOT_READY) — 트랜잭션 밖
     * ② SKU를 정한다: 요청의 skuId, 없으면 상품 기본 SKU
     * ③ 사용자 잠금 → 같은 상품·같은 SKU의 PRODUCT entry가 있으면 수량 더하기(99 초과면 400), 없으면 entry + 줄 INSERT
     *    (같은 상품이라도 옵션이 다르면 다른 줄)
     * ④ version + 1, outbox CartItemsAdded(1), 상품 캐시 갱신
     */
    public AddCartItemResponse addItem(String userId, AddCartItemRequest request) {
        String productId = request.productId().trim();
        ProductInfo product = findForAdd(productId)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.PRODUCT_NOT_FOUND));
        // 확인 순서: 판매 상태 모름(503) → 품절(409) → 판매가 모름(503).
        // 품절로 확인된 상품은 판매가가 없어도 409 PRODUCT_SOLD_OUT으로 답한다 (ORD-001)
        if (product.isSaleStatusUnknown()) {
            throw new BusinessException(OrderErrorCode.PRODUCT_NOT_READY);
        }
        if (product.isSoldOut()) {
            throw new BusinessException(OrderErrorCode.PRODUCT_SOLD_OUT);
        }
        if (product.isSalePriceUnknown()) {
            throw new BusinessException(OrderErrorCode.PRODUCT_NOT_READY);
        }
        int add = request.quantityOrDefault();
        String cartId = Ids.cartId(userId);
        // TODO(ORD-001 옵션 확인): 요청 skuId가 이 상품의 옵션인지, 그 옵션의 판매 상태·판매가가 확인됐는지 검사해야 한다.
        //  지금 쓰는 CAT-I01 응답에는 옵션 목록(options)이 없어 확인할 수 없다 (옵션 목록은 CAT-001에만 있음).
        //  catalog가 내부 API로 옵션 정보를 주면, 없는 옵션은 404 PRODUCT_NOT_FOUND, 품절 옵션은 409,
        //  판매 상태·판매가 미확인 옵션은 503 PRODUCT_NOT_READY로 막는다. 그 전까지는 받은 값을 그대로 저장한다.
        String skuId = request.skuId() == null || request.skuId().isBlank()
                ? product.skuOrProductId() : request.skuId().trim();

        return tx.execute(status -> {
            repository.lockCart(cartId, userId);
            Optional<CartRepository.GeneralLine> existing = repository.findGeneralLine(cartId, productId, skuId);
            String entryId;
            String cartItemId;
            int quantity;
            if (existing.isPresent()) {
                entryId = existing.get().entryId();
                cartItemId = existing.get().cartItemId();
                quantity = existing.get().quantity() + add;
                if (quantity > MAX_QUANTITY) {
                    throw new BusinessException(OrderErrorCode.QUANTITY_ABOVE_MAX);
                }
                repository.updateQuantity(cartItemId, quantity);
            } else {
                entryId = Ids.entry();
                cartItemId = Ids.cartItem();
                quantity = add;
                repository.insertEntry(entryId, cartId, PRODUCT, null, null, null);
                repository.insertItem(cartItemId, entryId, productId, skuId, quantity, null,
                        products.payloadOf(product));
            }
            long version = repository.bumpVersion(cartId);
            outbox.cartItemsAdded(cartId, version, userId, entryId, PRODUCT, 1);
            snapshots.upsert(product);
            return new AddCartItemResponse(cartItemId, productId, skuId, quantity, repository.countEntries(cartId));
        });
    }

    /** ORD-001: 상품 서비스 장애(503 SERVICE_UNAVAILABLE)는 팀 명세대로 503 PRODUCT_NOT_READY로 바꾼다. */
    private Optional<ProductInfo> findForAdd(String productId) {
        try {
            return catalog.findOne(productId);
        } catch (BusinessException e) {
            if (e.getErrorCode() == OrderErrorCode.SERVICE_UNAVAILABLE) {
                throw new BusinessException(OrderErrorCode.PRODUCT_NOT_READY, null, e);
            }
            throw e;
        }
    }

    /**
     * API-ORD-002 조합 단위 담기
     * ① 출처별 구성: AI_COMBINATION → 조합 서비스(API-CMB-I01), FEED → 커뮤니티(API-COM-I01),
     *    SAVED_COMBINATION → 우리 saved_combination(_item),
     *    PURCHASED_COMBINATION → 우리 구매 조합의 결제한 구성(order_line). 결제만 하고 저장하지 않은 조합을 C-01에서 담는다
     *    (김민서 C-01·M-04 문서 2-3 "장바구니 담기: 항상"). entry는 주문 다시 담기와 같은 REORDER로 넣어
     *    장바구니 조회(detailRef PURCHASED)·결제(구매 당시 인원·상황·이미지)를 그대로 쓴다
     * ② AI_COMBINATION이고 알레르기 경고가 있는데 확인하지 않았으면 409
     * ③ 같은 상품은 한 줄로 합침. 상품 서비스에 없는 상품(판매 종료)은 담지 않음. 품절 상품은 담음
     * ④ 사용자 잠금 → entry 1개 + 줄 N개 → version + 1 → outbox CartItemsAdded(N)
     * 같은 조합을 두 번 담으면 entry가 하나 더 생긴다.
     */
    public CartDto.AddCombinationResponse addCombination(String userId, CartDto.AddCombinationRequest request) {
        String sourceType = request.sourceType();
        String sourceId = request.sourceId().trim();
        boolean feed = "FEED".equals(sourceType);
        String entryKind = PURCHASED_COMBINATION.equals(sourceType) ? REORDER : sourceType;

        Composition composition = switch (sourceType) {
            case "FEED" -> community.getFeedComposition(sourceId);
            case "SAVED_COMBINATION" -> savedComposition(userId, sourceId);
            case PURCHASED_COMBINATION -> purchasedComposition(userId, sourceId);
            default -> combinations.getSnapshot(sourceId, userId);
        };
        if ("AI_COMBINATION".equals(sourceType) && composition.allergyWarningCount() > 0 && !request.confirmed()) {
            throw new BusinessException(OrderErrorCode.ALLERGY_CONFIRM_REQUIRED);
        }

        Map<String, Line> lines = mergeLines(composition.items());
        if (lines.isEmpty()) {
            throw new BusinessException(OrderErrorCode.SOURCE_NOT_FOUND, "조합에 담을 상품이 없어요.");
        }
        Map<String, ProductInfo> found = catalog.findMany(lines.keySet());
        lines.keySet().retainAll(found.keySet());
        if (lines.isEmpty()) {
            throw new BusinessException(OrderErrorCode.PRODUCT_NOT_FOUND, "담을 수 있는 상품이 없어요.");
        }
        String cartId = Ids.cartId(userId);

        return tx.execute(status -> {
            repository.lockCart(cartId, userId);
            String entryId = Ids.entry();
            repository.insertEntry(entryId, cartId, entryKind, feed ? null : sourceId, feed ? sourceId : null,
                    composition.title());
            insertLines(entryId, lines, found);
            long version = repository.bumpVersion(cartId);
            outbox.cartItemsAdded(cartId, version, userId, entryId, entryKind, lines.size());
            // 상품 ID 오름차순으로 갱신한다 (교착 방지, ProductSnapshotRepository 설명 참고)
            lines.keySet().stream().sorted().forEach(id -> snapshots.upsert(found.get(id)));
            return new CartDto.AddCombinationResponse(entryId, composition.title(), lines.size(),
                    repository.countEntries(cartId));
        });
    }

    /**
     * API-ORD-003 주문 상품 다시 담기
     * ① 주문 확인: 없거나 PAID가 아니면 404, 남의 주문이면 403
     * ② PRODUCT 그룹의 줄 + 품절로 빠진 상품(checkout_exclusion) → 일반 상품으로 (같은 상품·같은 SKU면 합침, 99에서 멈춤)
     *    품절 제외 상품은 어느 조합에서 빠졌는지 DDL에 없어 일반 상품으로 담는다
     * ③ 조합 그룹 → 그룹마다 REORDER entry (source_combination_id = 구매 조합 ID)
     * ④ 상품 서비스에 없는 상품(판매 종료)은 담지 않는다. version + 1, outbox CartItemsAdded(담은 줄 수)
     * 명세 "같은 구성으로": 주문 때의 SKU(order_line·checkout_exclusion.sku_id)로 담는다. 없으면 상품 기본 SKU.
     */
    public CartDto.ReorderResponse reorder(String userId, String orderId) {
        OrderRepository.OrderHead order = orders.findOrder(orderId)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.ORDER_NOT_FOUND));
        if (!order.userId().equals(userId)) {
            throw new BusinessException(OrderErrorCode.FORBIDDEN);
        }
        if (!"PAID".equals(order.status())) {
            throw new BusinessException(OrderErrorCode.ORDER_NOT_FOUND);
        }

        record Combo(String title, String purchaseCombinationId, Map<String, Line> lines) {}
        Map<GeneralKey, Integer> general = new LinkedHashMap<>();
        Map<String, Combo> combos = new LinkedHashMap<>();
        Map<String, String> kindOf = new LinkedHashMap<>();
        for (OrderRepository.GroupRow g : orders.findGroups(orderId)) {
            kindOf.put(g.orderGroupId(), g.groupKind());
            if (!PRODUCT.equals(g.groupKind())) {
                combos.put(g.orderGroupId(), new Combo(g.title(), g.purchaseCombinationId(), new LinkedHashMap<>()));
            }
        }
        for (OrderRepository.LineRow l : orders.findLines(orderId)) {
            if (PRODUCT.equals(kindOf.get(l.orderGroupId()))) {
                general.merge(new GeneralKey(l.productId(), l.skuId()), l.quantity(), CartService::addCapped);
            } else if (combos.containsKey(l.orderGroupId())) {
                combos.get(l.orderGroupId()).lines().merge(l.productId(), new Line(l.quantity(), l.role(), l.skuId()),
                        Line::plus);
            }
        }
        orders.findExclusions(orderId).forEach(x ->
                general.merge(new GeneralKey(x.productId(), x.skuId()), x.quantity(), CartService::addCapped));

        Set<String> productIds = new LinkedHashSet<>();
        general.keySet().forEach(k -> productIds.add(k.productId()));
        combos.values().forEach(c -> productIds.addAll(c.lines().keySet()));
        Map<String, ProductInfo> found = catalog.findMany(productIds);
        general.keySet().removeIf(k -> !found.containsKey(k.productId()));
        combos.values().forEach(c -> c.lines().keySet().retainAll(found.keySet()));
        combos.values().removeIf(c -> c.lines().isEmpty());

        int lineCount = general.size() + combos.values().stream().mapToInt(c -> c.lines().size()).sum();
        if (lineCount == 0) {
            throw new BusinessException(OrderErrorCode.PRODUCT_NOT_FOUND, "다시 담을 수 있는 상품이 없어요.");
        }
        int soldOutCount = (int) general.keySet().stream().filter(k -> found.get(k.productId()).isSoldOut()).count()
                + (int) combos.values().stream().flatMap(c -> c.lines().keySet().stream())
                .filter(id -> found.get(id).isSoldOut()).count();
        String cartId = Ids.cartId(userId);

        return tx.execute(status -> {
            repository.lockCart(cartId, userId);
            general.forEach((key, quantity) -> addGeneralCapped(cartId, found.get(key.productId()), key.skuId(), quantity));
            for (Combo c : combos.values()) {
                String entryId = Ids.entry();
                repository.insertEntry(entryId, cartId, "REORDER", c.purchaseCombinationId(), null, c.title());
                insertLines(entryId, c.lines(), found);
            }
            long version = repository.bumpVersion(cartId);
            outbox.cartItemsAdded(cartId, version, userId, null, "REORDER", lineCount);
            found.values().forEach(snapshots::upsert);
            return new CartDto.ReorderResponse(general.size(), combos.size(), soldOutCount,
                    repository.countEntries(cartId));
        });
    }

    /**
     * API-ORD-004 장바구니 조회 (팀 API 명세서 v1.0)
     * ① entry·줄을 같은 시점으로 읽는다
     * ② 상품 정보를 한 번에 받는다 (장애면 product_snapshot → product_payload로 채움)
     * ③ FEED entry는 커뮤니티에서 작성자 닉네임을 받는다 (저장하지 않음). 실패하면 null
     * ④ detailRef (C-01 조합 상세용): SAVED_COMBINATION → SAVED 저장 조합 ID, REORDER → PURCHASED 구매 조합 ID, FEED → FEED 피드 ID,
     *    AI_COMBINATION → null (AI 조합 상세는 S-08, 팀 미정 FN-CMB-002)
     */
    public CartView.Cart getCart(String userId) {
        String cartId = Ids.cartId(userId);
        record Read(List<CartRepository.EntryRow> entries, List<CartRepository.ItemRow> items) {}
        Read read = readTx.execute(status -> new Read(repository.findEntries(cartId), repository.findItems(cartId)));
        if (read.items().isEmpty()) {
            return new CartView.Cart(List.of(), List.of(), 0);
        }

        ProductLookup.Result shown = lookupFor(read.items());
        Map<String, String> nicknames = new LinkedHashMap<>();
        read.entries().stream().filter(e -> "FEED".equals(e.entryKind())).map(CartRepository.EntryRow::sourcePostId)
                .distinct().forEach(postId -> nicknames.put(postId, nicknameOf(postId)));

        Map<String, List<CartRepository.ItemRow>> byEntry = new LinkedHashMap<>();
        read.items().forEach(r -> byEntry.computeIfAbsent(r.entryId(), k -> new ArrayList<>()).add(r));

        List<CartView.Combination> combos = new ArrayList<>();
        List<CartView.Item> general = new ArrayList<>();
        for (CartRepository.EntryRow e : read.entries()) {
            List<CartRepository.ItemRow> rows = byEntry.getOrDefault(e.entryId(), List.of());
            List<CartView.Item> items = rows.stream().map(r -> toItem(r, shown.get(r.productId()))).toList();
            if (PRODUCT.equals(e.entryKind())) {
                general.addAll(items);
                continue;
            }
            long amount = items.stream().mapToLong(CartView.Item::amount).sum();
            long payable = items.stream().filter(i -> !i.soldOut()).mapToLong(CartView.Item::amount).sum();
            boolean isFeed = "FEED".equals(e.entryKind());
            combos.add(new CartView.Combination(e.entryId(), e.entryKind(), sourceIdOf(e), detailRefOf(e), e.title(),
                    isFeed ? nicknames.get(e.sourcePostId()) : null, items.size(), amount, payable, items));
        }
        return new CartView.Cart(combos, general, read.items().size());
    }

    /** API-ORD-005 장바구니 개수 조회. 일반 상품 행·조합 묶음을 각 1개로 센다(팀 명세). 상품 서비스는 부르지 않는다. */
    public CartDto.CountResponse count(String userId) {
        return new CartDto.CountResponse(repository.countEntries(Ids.cartId(userId)));
    }

    /**
     * API-ORD-006 장바구니 상품 수량 변경 (일반 상품, 조합 안 상품 모두)
     * ① 1 미만 400 QUANTITY_BELOW_MIN, 99 초과 400 QUANTITY_ABOVE_MAX
     * ② 사용자 잠금 → 줄이 없으면 404, 남의 줄이면 403 → UPDATE → version + 1
     * ③ 줄 금액, 조합 안 줄이면 그 조합의 결제 금액(품절 제외 합) — 트랜잭션 밖 (상품 서비스 호출)
     */
    public CartDto.ChangeQuantityResponse changeQuantity(String userId, String cartItemId,
                                                         CartDto.ChangeQuantityRequest request) {
        int quantity = request.quantity();
        if (quantity < 1) {
            throw new BusinessException(OrderErrorCode.QUANTITY_BELOW_MIN);
        }
        if (quantity > MAX_QUANTITY) {
            throw new BusinessException(OrderErrorCode.QUANTITY_ABOVE_MAX);
        }
        String cartId = Ids.cartId(userId);

        record Changed(String entryId, String productId) {}
        Changed changed = tx.execute(status -> {
            repository.lockCart(cartId, userId);
            CartRepository.ItemOwner owner = ownedItem(cartId, cartItemId);
            repository.updateQuantity(cartItemId, quantity);
            repository.bumpVersion(cartId);
            return new Changed(owner.entryId(), owner.productId());
        });

        List<CartRepository.ItemRow> inEntry = repository.findItemsInEntry(changed.entryId());
        ProductLookup.Result shown = lookupFor(inEntry);
        long amount = shown.get(changed.productId()).amount(quantity);
        long payable = inEntry.stream()
                .filter(r -> !shown.get(r.productId()).soldOut())
                .mapToLong(r -> shown.get(r.productId()).amount(r.quantity()))
                .sum();
        boolean inCombination = !inEntry.isEmpty() && !PRODUCT.equals(inEntry.get(0).entryKind());
        return new CartDto.ChangeQuantityResponse(cartItemId, quantity, amount,
                inCombination ? changed.entryId() : null, inCombination ? payable : null);
    }

    /**
     * API-ORD-007 선택 대상 금액·수량 계산 (팀 API 명세서 v1.0: 요청마다 선택 ID를 받는다, DB-35)
     * 고른 일반 상품 줄 + 고른 조합의 모든 줄에 가격·품절을 붙여 계산한다. 아무것도 안 골랐으면 0.
     */
    public CartDto.SelectionSummaryResponse selectionSummary(String userId, CartDto.SelectionRequest request) {
        String cartId = Ids.cartId(userId);
        record Read(CartSelection.Selected selected, int total) {}
        Read read = readTx.execute(status -> new Read(
                selection.resolve(cartId, request.itemIds(), request.combinationIds()), repository.countLines(cartId)));

        List<CartRepository.ItemRow> rows = read.selected().items();
        ProductLookup.Result shown = lookupFor(rows);
        int payableQuantity = 0;
        long payableAmount = 0;
        int excluded = 0;
        for (CartRepository.ItemRow r : rows) {
            ProductLookup.Shown p = shown.get(r.productId());
            if (p.soldOut()) {
                excluded++;
            } else {
                payableQuantity += r.quantity();
                payableAmount += p.amount(r.quantity());
            }
        }
        return new CartDto.SelectionSummaryResponse(rows.size(), read.total(), payableQuantity, payableAmount, excluded);
    }

    /**
     * API-ORD-008 장바구니 상품 삭제 (일반 상품 줄, 조합 안 상품 줄 모두)
     * 사용자 잠금 → 404/403 → 줄 삭제 → 그 entry에 남은 줄이 없으면 entry도 삭제 → version + 1
     */
    public void deleteItem(String userId, String cartItemId) {
        String cartId = Ids.cartId(userId);
        tx.executeWithoutResult(status -> {
            repository.lockCart(cartId, userId);
            CartRepository.ItemOwner owner = ownedItem(cartId, cartItemId);
            repository.deleteItem(cartItemId);
            repository.deleteEntryIfEmpty(owner.entryId());
            repository.bumpVersion(cartId);
        });
    }

    /**
     * API-ORD-009 장바구니 조합 삭제
     * 사용자 잠금 → 없거나 일반 상품 entry면 404 CART_COMBINATION_NOT_FOUND, 남의 것이면 403
     * → 줄 삭제 → entry 삭제 (CASCADE 없음) → version + 1
     */
    public void deleteEntry(String userId, String entryId) {
        String cartId = Ids.cartId(userId);
        tx.executeWithoutResult(status -> {
            repository.lockCart(cartId, userId);
            CartRepository.EntryOwner owner = repository.findEntryOwners(List.of(entryId)).stream().findFirst()
                    .orElseThrow(() -> new BusinessException(OrderErrorCode.CART_COMBINATION_NOT_FOUND));
            if (!owner.cartId().equals(cartId)) {
                throw new BusinessException(OrderErrorCode.FORBIDDEN);
            }
            if (PRODUCT.equals(owner.entryKind())) {
                throw new BusinessException(OrderErrorCode.CART_COMBINATION_NOT_FOUND);
            }
            repository.deleteItemsOfEntries(List.of(entryId));
            repository.deleteEntries(List.of(entryId));
            repository.bumpVersion(cartId);
        });
    }

    /**
     * API-ORD-010 장바구니 선택 삭제 (팀 API 명세서 v1.0: 요청에 고른 ID)
     * ① 둘 다 비면 400 EMPTY_SELECTION
     * ② 사용자 잠금 → ID 확인 (없는 ID 400) → 고른 entry의 줄 → entry 삭제 → version + 1
     */
    public CartDto.BatchDeleteResponse batchDelete(String userId, CartDto.SelectionRequest request) {
        if (request.isEmpty()) {
            throw new BusinessException(OrderErrorCode.EMPTY_SELECTION, "삭제할 항목을 선택해 주세요.");
        }
        String cartId = Ids.cartId(userId);
        return tx.execute(status -> {
            repository.lockCart(cartId, userId);
            CartSelection.Selected selected = selection.resolve(cartId, request.itemIds(), request.combinationIds());
            int deletedItems = (int) selected.items().stream().filter(i -> PRODUCT.equals(i.entryKind())).count();
            int deletedCombinations = (int) selected.entries().stream().filter(e -> !PRODUCT.equals(e.entryKind())).count();
            repository.deleteItemsOfEntries(selected.entryIds());
            repository.deleteEntries(selected.entryIds());
            repository.bumpVersion(cartId);
            return new CartDto.BatchDeleteResponse(deletedItems, deletedCombinations, repository.countEntries(cartId));
        });
    }

    // ------------------------------------------------------------------ 도우미

    /** 조합 안 상품 한 줄: 수량과 역할(MAIN/SIDE). 같은 상품이 두 번 나오면 수량을 합치고 처음 역할을 쓴다. */
    /** skuId: 조합이 고른 SKU. 없으면 담을 때 상품 기본 SKU를 쓴다. */
    private record Line(int quantity, String role, String skuId) {
        Line plus(Line other) {
            return new Line(addCapped(quantity, other.quantity), role != null ? role : other.role,
                    skuId != null ? skuId : other.skuId);
        }
    }

    private static Map<String, Line> mergeLines(List<Composition.Item> items) {
        Map<String, Line> lines = new LinkedHashMap<>();
        if (items == null) {
            return lines;
        }
        for (Composition.Item i : items) {
            if (i == null || i.productId() == null || i.productId().isBlank() || i.quantity() <= 0) {
                continue;
            }
            lines.merge(i.productId().trim(), new Line(Math.min(i.quantity(), MAX_QUANTITY), i.role(), i.skuId()), Line::plus);
        }
        return lines;
    }

    private void insertLines(String entryId, Map<String, Line> lines, Map<String, ProductInfo> found) {
        lines.forEach((productId, line) -> {
            ProductInfo p = found.get(productId);
            repository.insertItem(Ids.cartItem(), entryId, productId,
                    line.skuId() != null ? line.skuId() : p.skuOrProductId(), line.quantity(), line.role(),
                    products.payloadOf(p));
        });
    }

    /** 다시 담기에서 일반 상품 하나: 상품 ID + 주문 때 SKU (없으면 null → 상품 기본 SKU). */
    private record GeneralKey(String productId, String skuId) {}

    /** 다시 담기용 일반 상품 담기: 같은 상품·같은 SKU가 있으면 합치되 99에서 멈춘다. 잠금 안에서만 부른다. */
    private void addGeneralCapped(String cartId, ProductInfo product, String orderedSkuId, int quantity) {
        String skuId = orderedSkuId == null || orderedSkuId.isBlank() ? product.skuOrProductId() : orderedSkuId;
        Optional<CartRepository.GeneralLine> existing = repository.findGeneralLine(cartId, product.productId(), skuId);
        if (existing.isPresent()) {
            repository.updateQuantity(existing.get().cartItemId(), addCapped(existing.get().quantity(), quantity));
            return;
        }
        String entryId = Ids.entry();
        repository.insertEntry(entryId, cartId, PRODUCT, null, null, null);
        repository.insertItem(Ids.cartItem(), entryId, product.productId(), skuId,
                Math.min(quantity, MAX_QUANTITY), null, products.payloadOf(product));
    }

    /** 저장 조합(우리 테이블)을 구성으로. 없거나 해제된 것은 404, 남의 것은 403. */
    private Composition savedComposition(String userId, String savedCombinationId) {
        SavedCombinationRepository.SavedHead head = saved.findHead(savedCombinationId)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.SOURCE_NOT_FOUND));
        if (!head.userId().equals(userId)) {
            throw new BusinessException(OrderErrorCode.FORBIDDEN);
        }
        if (!head.saved()) {
            throw new BusinessException(OrderErrorCode.SOURCE_NOT_FOUND, "저장이 해제된 조합이에요.");
        }
        List<Composition.Item> items = saved.findItems(savedCombinationId).stream()
                .map(i -> new Composition.Item(i.productId(), i.skuId(), i.quantity(), i.role()))
                .toList();
        return new Composition(head.title(), head.imageUrl(), null, 0, null, null, null, null, items);
    }

    /**
     * 구매 조합(우리 purchased_combination)의 결제한 구성. 없으면 404, 남의 것은 403.
     * 결제한 실제 구성이라 품절로 빠졌던 상품은 처음부터 없다. 주문 때의 SKU로 담는다 (다시 담기와 같음).
     */
    private Composition purchasedComposition(String userId, String purchaseCombinationId) {
        PurchasedCombinationRepository.PurchasedRow p = purchased.find(purchaseCombinationId)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.SOURCE_NOT_FOUND));
        if (!p.userId().equals(userId)) {
            throw new BusinessException(OrderErrorCode.FORBIDDEN);
        }
        List<Composition.Item> items = purchased.findLines(p.orderGroupId()).stream()
                .map(l -> new Composition.Item(l.productId(), l.skuId(), l.quantity(), l.role()))
                .toList();
        return new Composition(p.title(), p.imageUrl(), null, 0, null, null, null, null, items);
    }

    private CartRepository.ItemOwner ownedItem(String cartId, String cartItemId) {
        CartRepository.ItemOwner owner = repository.findItemOwner(cartItemId)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.CART_ITEM_NOT_FOUND));
        if (!owner.cartId().equals(cartId)) {
            throw new BusinessException(OrderErrorCode.FORBIDDEN);
        }
        return owner;
    }

    private ProductLookup.Result lookupFor(List<CartRepository.ItemRow> rows) {
        Set<String> ids = new LinkedHashSet<>();
        Map<String, String> payloads = new LinkedHashMap<>();
        rows.forEach(r -> {
            ids.add(r.productId());
            if (r.productPayload() != null) {
                payloads.putIfAbsent(r.productId(), r.productPayload());
            }
        });
        return products.lookup(ids, payloads);
    }

    private String nicknameOf(String feedId) {
        try {
            return community.getFeedComposition(feedId).authorNickname();
        } catch (BusinessException e) {
            return null; // 닉네임은 보조 정보라 커뮤니티 장애·삭제된 피드면 비워 둔다
        }
    }

    private static String sourceIdOf(CartRepository.EntryRow e) {
        return "FEED".equals(e.entryKind()) ? e.sourcePostId() : e.sourceCombinationId();
    }

    private static CartView.Item toItem(CartRepository.ItemRow r, ProductLookup.Shown p) {
        return new CartView.Item(r.cartItemId(), r.productId(), p.name(), p.imageUrl(), p.price(),
                p.discountPrice(), r.quantity(), p.amount(r.quantity()), p.soldOut());
    }

    private static CartView.DetailRef detailRefOf(CartRepository.EntryRow e) {
        return switch (e.entryKind()) {
            case "SAVED_COMBINATION" -> new CartView.DetailRef("SAVED", e.sourceCombinationId());
            case "REORDER" -> new CartView.DetailRef("PURCHASED", e.sourceCombinationId());
            case "FEED" -> new CartView.DetailRef("FEED", e.sourcePostId());
            default -> null;
        };
    }

    /** 같은 상품 수량 합치기. 99를 넘지 않게 자른다. */
    private static int addCapped(int a, int b) {
        return Math.min(a + b, MAX_QUANTITY);
    }
}

package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.ErrorResponse;
import com.yorijori.order.client.CatalogClient;
import com.yorijori.order.client.CombinationClient;
import com.yorijori.order.client.CommunityClient;
import com.yorijori.order.client.Composition;
import com.yorijori.order.client.InventoryClient;
import com.yorijori.order.client.ProductInfo;
import com.yorijori.order.domain.Ids;
import com.yorijori.order.domain.ImageFallback;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.domain.Times;
import com.yorijori.order.dto.CartDto;
import com.yorijori.order.dto.OrderDto;
import com.yorijori.order.repository.CartRepository;
import com.yorijori.order.repository.CommandReceiptRepository;
import com.yorijori.order.repository.OrderRepository;
import com.yorijori.order.repository.OutboxRepository;
import com.yorijori.order.repository.SavedCombinationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * 결제 (팀 API 명세서 v1.0 ORD-011·012). 실제 PG 결제는 하지 않는다 (모의 결제).
 *
 * 두 API의 차이는 "무엇을 결제하나"뿐이고, 저장 과정은 pay()를 같이 쓴다.
 * | 단계   | ORD-011 (CART)                                   | ORD-012 (DIRECT)                    |
 * | 준비   | 요청의 cartItemIds·cartCombinationIds → entry     | AI 조합 구성 받기, 알레르기 확인     |
 * | 저장   | 고른 묶음이 그대로인지 확인 → 결제한 묶음 삭제 상태 | 장바구니는 잠금만                    |
 *
 * 트랜잭션 (팀 명세 ORD-011: 주문·묶음·상품·구매 조합을 한 트랜잭션에 저장)
 * - 준비 (잠금 짧게): 멱등 확인, 선택 확인
 * - 밖: 상품 서비스(API-CAT-I01)로 지금 가격·품절 확인. 대신 값(snapshot/payload)은 쓰지 않는다.
 *        응답이 없거나 판매 상태·판매가를 모르면 503 CHECKOUT_NOT_READY.
 *        조합 그룹의 인원·상황·이미지(조합·커뮤니티 서비스)도 여기서 받는다
 * - 저장 (한 트랜잭션): 사용자 잠금 → 멱등 재확인 → 고른 묶음 비교 → purchase_order PAID, order_group/line,
 *        checkout_exclusion, purchased_combination, checkout_stock_result(NOT_APPLIED) → 장바구니 정리
 *        → outbox OrderPaid(EVT-002) → command_receipt.
 *        중간에 실패하면 모두 되돌아가고 아무것도 남지 않으므로 같은 키로 다시 보내면 처음부터 다시 처리한다.
 *        처리 중(PENDING) 상태를 커밋하지 않으므로 서버가 중간에 죽어도 409에 갇히지 않는다.
 *        같은 키가 동시에 오면 사용자 잠금에서 기다렸다가 먼저 끝난 결과(command_receipt)를 돌려받는다.
 * - 재고: 공개 주문은 재고를 바꾸지 않는다 (명세 API-CAT-I04는 격리 통합 테스트 전용). checkout_stock_result는 NOT_APPLIED.
 *        inventory-test 프로필(InventoryClient가 있을 때)에서만 payWithStock으로 예약 → 모의 결제 → 확정/해제한다.
 *
 * 결제 중 장바구니 변경 감지 (ORD-011): 선택은 저장하지 않으므로(DB-35) 고른 묶음의 줄 목록(줄 ID·상품·수량)을
 * "지문"으로 기억해 저장 트랜잭션에서 비교한다. 다르면 409 CART_CHANGED [제안].
 */
@Service
public class CheckoutService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);

    static final String COMMAND_CHECKOUT_CART = "CHECKOUT_CART";
    static final String COMMAND_CHECKOUT_DIRECT = "CHECKOUT_DIRECT";
    private static final String PRODUCT = "PRODUCT";
    private static final String AI_COMBINATION = "AI_COMBINATION";
    private static final String SAVED_COMBINATION = "SAVED_COMBINATION";

    private final CartRepository carts;
    private final CartSelection selection;
    private final OrderRepository orders;
    private final SavedCombinationRepository saved;
    private final CommandReceiptRepository receipts;
    private final OutboxRepository outbox;
    private final CatalogClient catalog;
    private final CombinationClient combinations;
    private final CommunityClient community;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    /** inventory-test 프로필에서만 있다. 없으면 재고를 바꾸지 않는다 (공개 결제). */
    private final Optional<InventoryClient> inventory;

    public CheckoutService(CartRepository carts, CartSelection selection, OrderRepository orders,
                           SavedCombinationRepository saved, CommandReceiptRepository receipts, OutboxRepository outbox,
                           CatalogClient catalog, CombinationClient combinations, CommunityClient community,
                           TransactionTemplate tx, ObjectMapper json, Optional<InventoryClient> inventory) {
        this.inventory = inventory;
        this.carts = carts;
        this.selection = selection;
        this.orders = orders;
        this.saved = saved;
        this.receipts = receipts;
        this.outbox = outbox;
        this.catalog = catalog;
        this.combinations = combinations;
        this.community = community;
        this.tx = tx;
        this.json = json;
    }

    // ------------------------------------------------------------------ 계산 중간 결과

    /** 결제되는 줄 1개 (구매 당시 값으로 고정). */
    private record PaidLine(String productId, String skuId, String name, String optionName, String imageUrl,
                            String role, int quantity, long unitPrice, String catalogVersion) {
        long total() { return unitPrice * quantity; }
    }

    /** 결제할 상품 줄 1개 (장바구니 줄 또는 조합 구성 줄). */
    private record SourceLine(String productId, String skuId, int quantity, String role) {}

    /** 주문 그룹 1개 = 조합 1개, 또는 일반 상품 entry 전부를 모은 PRODUCT 1개. */
    private record Group(String kind, String sourceCombinationId, String sourcePostId, String title,
                         Integer servings, String situationKey, String imageUrl, List<PaidLine> lines) {
        boolean isCombination() { return !PRODUCT.equals(kind); }
        String sourceId() { return "FEED".equals(kind) ? sourcePostId : sourceCombinationId; }
    }

    private record Prepared(List<CartRepository.EntryRow> entries, List<CartRepository.ItemRow> items,
                            List<String> fingerprint) {}

    /** pay()에 넘기는 결제 계획. fingerprint는 장바구니 결제만 (바로 구매는 null). */
    private record Plan(String userId, String commandId, String commandType, String requestHash,
                        String checkoutSource, List<Group> groups, List<OrderDto.ExcludedItem> excluded, long payable,
                        List<String> paidEntryIds, List<String> fingerprint) {
        boolean fromCart() { return fingerprint != null; }
        int paidItemCount() { return groups.stream().mapToInt(g -> g.lines().size()).sum(); }
    }

    /** Tx-B 안에서 만든 값 (응답 만들기용). */
    private record PaidResult(String orderId, OffsetDateTime paidAt, List<OrderDto.PurchasedCombinationRef> purchased) {}

    // ------------------------------------------------------------------ API-ORD-011

    public OrderDto.CheckoutResponse checkoutCart(String userId, String idempotencyKey, CartDto.SelectionRequest request) {
        String commandId = checkKey(idempotencyKey);
        List<String> itemIds = request.itemIds();
        List<String> combinationIds = request.combinationIds();
        Map<String, Object> body = new TreeMap<>();
        body.put("cartCombinationIds", combinationIds.stream().sorted().toList());
        body.put("cartItemIds", itemIds.stream().sorted().toList());
        String requestHash = CommandReceiptRepository.sha256(json.writeValueAsString(body));
        String cartId = Ids.cartId(userId);

        // 준비: 멱등 → 선택 확인
        Object first = inTx(status -> {
            carts.lockCart(cartId, userId);
            Optional<OrderDto.CheckoutResponse> replay = replayIfDone(userId, commandId, COMMAND_CHECKOUT_CART,
                    requestHash, OrderDto.CheckoutResponse.class);
            if (replay.isPresent()) {
                return replay.get();
            }
            if (request.isEmpty()) {
                throw new BusinessException(OrderErrorCode.EMPTY_SELECTION);
            }
            CartSelection.Selected chosen = selection.resolve(cartId, itemIds, combinationIds);
            return new Prepared(chosen.entries(), chosen.items(), fingerprint(chosen.items()));
        });
        if (first instanceof OrderDto.CheckoutResponse done) {
            return done; // 같은 키 재요청 → 처음 응답 그대로
        }
        Prepared prepared = (Prepared) first;

        // 지금 가격·품절 (대신 값 금지)
        Map<String, ProductInfo> live = findLive(prepared.items().stream().map(CartRepository.ItemRow::productId).toList());
        List<OrderDto.ExcludedItem> excluded = new ArrayList<>();
        List<Group> groups = cartGroups(userId, prepared, live, excluded);
        long payable = payableOf(groups);
        if (groups.isEmpty()) {
            throw new BusinessException(OrderErrorCode.NOTHING_PAYABLE);
        }

        List<String> paidEntryIds = prepared.entries().stream().map(CartRepository.EntryRow::entryId).toList();
        Plan plan = new Plan(userId, commandId, COMMAND_CHECKOUT_CART, requestHash, "CART", groups, excluded,
                payable, paidEntryIds, prepared.fingerprint());
        return pay(plan, OrderDto.CheckoutResponse.class, r -> new OrderDto.CheckoutResponse(r.orderId(),
                format(r.paidAt()), payable, plan.paidItemCount(), excluded, r.purchased()));
    }

    // ------------------------------------------------------------------ API-ORD-012

    /**
     * API-ORD-012 조합 바로 구매. AI 조합 1개를 장바구니 없이 결제한다 (그룹 1개, checkout_source DIRECT).
     * 구성은 API-CMB-I01. 장바구니 항목은 건드리지 않는다 (사용자 잠금만 쓴다).
     */
    public OrderDto.DirectCheckoutResponse checkoutDirect(String userId, String idempotencyKey,
                                                          OrderDto.DirectCheckoutRequest request) {
        String commandId = checkKey(idempotencyKey);
        String combinationId = request.combinationId().trim();
        Map<String, Object> body = new TreeMap<>();
        body.put("combinationId", combinationId);
        body.put("allergyWarningConfirmed", request.confirmed());
        String requestHash = CommandReceiptRepository.sha256(json.writeValueAsString(body));
        String cartId = Ids.cartId(userId);

        // 준비: 멱등만
        Optional<OrderDto.DirectCheckoutResponse> replay = inTx(status -> {
            carts.lockCart(cartId, userId);
            return replayIfDone(userId, commandId, COMMAND_CHECKOUT_DIRECT, requestHash,
                    OrderDto.DirectCheckoutResponse.class);
        });
        if (replay.isPresent()) {
            return replay.get();
        }

        // 구성 받기 + 알레르기
        Composition c = notReady(() -> combinations.getSnapshot(combinationId, userId)); // 404·403·503
        if (c.allergyWarningCount() > 0 && !request.confirmed()) {
            throw new BusinessException(OrderErrorCode.ALLERGY_CONFIRM_REQUIRED, "알레르기 주의 상품이 있어요. 그래도 결제할까요?");
        }
        List<SourceLine> merged = mergeSameProduct(c.items().stream()
                .map(i -> new SourceLine(i.productId(), i.skuId(), i.quantity(), i.role())).toList());
        if (merged.isEmpty()) {
            throw new BusinessException(OrderErrorCode.SOURCE_NOT_FOUND, "조합에 담긴 상품이 없어요.");
        }

       
        Map<String, ProductInfo> live = findLive(merged.stream().map(SourceLine::productId).toList());
        List<OrderDto.ExcludedItem> excluded = new ArrayList<>();
        List<PaidLine> lines = priceLines(merged, live, excluded);
        if (lines.isEmpty()) {
            throw new BusinessException(OrderErrorCode.NOTHING_PAYABLE);
        }
        String title = c.title() == null || c.title().isBlank() ? "이름 없는 조합" : c.title();
        List<Group> groups = List.of(new Group(AI_COMBINATION, combinationId, null, title, c.headcount(),
                c.situationKey(), c.imageUrl(), lines));
        long payable = payableOf(groups);

        Plan plan = new Plan(userId, commandId, COMMAND_CHECKOUT_DIRECT, requestHash, "DIRECT", groups, excluded,
                payable, List.of(), null);
        return pay(plan, OrderDto.DirectCheckoutResponse.class, r -> new OrderDto.DirectCheckoutResponse(r.orderId(),
                format(r.paidAt()), payable, excluded, r.purchased().get(0).purchaseCombinationId()));
    }

    // ------------------------------------------------------------------ 공통 기록 과정

    /**
     * 주문 저장 (한 트랜잭션). 실패하면 전부 되돌아가고 주문·영수증이 남지 않는다.
     * 처리 중(PENDING) 주문을 따로 커밋하지 않으므로, 응답을 못 받은 사용자가 같은 키로 다시 보내면
     * 끝난 경우 처음 응답을, 아니면 처음부터 다시 처리한 결과를 받는다 (명세 ORD-011·012 재시도 안내).
     */
    private <T> T pay(Plan plan, Class<T> responseType, Function<PaidResult, T> toResponse) {
        if (inventory.isPresent()) {
            return payWithStock(inventory.get(), plan, responseType, toResponse);
        }
        return save(plan, Ids.newId(), false, responseType, toResponse);
    }

    /**
     * 주문 완료 기록 (한 트랜잭션).
     * stockHeld=false(공개 결제): 멱등·묶음 변경을 여기서 확인하고 PENDING 주문·재고 NOT_APPLIED를 같이 넣는다.
     * stockHeld=true(재고 검증 모드): PENDING 주문·재고 기록은 payWithStock이 이미 커밋했고 재고 확정(COMMITTED)까지 확인했다.
     *   같은 키 요청은 그 PENDING 주문 때문에 409가 되므로 멱등 확인을 다시 하지 않는다.
     */
    private <T> T save(Plan plan, String orderId, boolean stockHeld, Class<T> responseType,
                       Function<PaidResult, T> toResponse) {
        String userId = plan.userId();
        String cartId = Ids.cartId(userId);
        Map<String, Integer> stockBySku = stockBySku(plan.groups());

        return inTx(status -> {
            // 아래에서 임시 저장을 정리하므로 EVT-005 처리와 겹치지 않게 저장 조합 잠금을 먼저 잡는다.
            // 순서는 탈퇴 처리(WithdrawalRepository.lockUser)와 같게 저장 조합 → 장바구니 (반대면 교착)
            saved.lockUser(userId);
            carts.lockCart(cartId, userId);
            if (!stockHeld) {
                Optional<T> replay = replayIfDone(userId, plan.commandId(), plan.commandType(), plan.requestHash(),
                        responseType);
                if (replay.isPresent()) {
                    return replay.get(); // 계산하는 사이 같은 키 요청이 먼저 끝났음
                }
                if (plan.fromCart() && !plan.fingerprint().equals(currentFingerprint(cartId, plan.paidEntryIds()))) {
                    throw new BusinessException(OrderErrorCode.CART_CHANGED); // 계산하는 사이 고른 묶음이 바뀜 → 주문을 만들지 않는다
                }
            }
            OffsetDateTime paidAt = Times.now(); // 응답·이벤트·DB 시각을 같게 (UTC 초 단위)

            if (!stockHeld) {
                orders.insertPendingOrder(orderId, userId, plan.commandId(), plan.requestHash(), plan.checkoutSource(),
                        paidAt); // 같은 트랜잭션 안에서 아래 markPaid로 PAID가 된다. PENDING은 밖에서 보이지 않는다
            }
            List<OrderDto.PurchasedCombinationRef> purchased = new ArrayList<>();
            for (Group g : plan.groups()) {
                String groupId = Ids.newId();
                orders.insertGroup(groupId, orderId, g.kind(), g.sourceCombinationId(), g.sourcePostId(),
                        g.isCombination() ? g.title() : null, g.servings(), g.situationKey());
                for (PaidLine l : g.lines()) {
                    orders.insertLine(Ids.newId(), groupId, l.productId(), l.skuId(), l.name(), l.optionName(),
                            l.imageUrl(), l.role(), l.quantity(), l.unitPrice(), l.total(), l.catalogVersion());
                }
                if (g.isCombination()) {
                    String pcId = Ids.newId();
                    // 조합 사진이 없으면 메인 먼저, 그다음 줄 순서대로 사진이 있는 첫 상품 (fallbackImageUrl과 같은 규칙, WBS 2.6.10).
                    // 첫 줄을 그대로 쓰면 메인을 빼고 다시 넣은 조합([사이드, 메인])에서 사이드 사진이 대표가 된다
                    String productImage = ImageFallback.firstUsable(g.lines().stream()
                            .sorted(Comparator.comparingInt(l -> "MAIN".equals(l.role()) ? 0 : 1))
                            .map(PaidLine::imageUrl).toList());
                    orders.insertPurchasedCombination(pcId, groupId, userId, g.title(), g.servings(),
                            g.imageUrl() != null ? g.imageUrl() : productImage,
                            g.situationKey(), paidAt);
                    purchased.add(new OrderDto.PurchasedCombinationRef(pcId, g.title()));
                }
            }
            plan.excluded().forEach(x -> orders.insertExclusion(Ids.newId(), orderId, x.productId(),
                    x.skuId(), x.quantity(), x.reasonCode()));
            if (!stockHeld) {
                // 공개 주문은 재고를 바꾸지 않는다 (API-CAT-I04는 격리 테스트 전용) → 재고 결과는 NOT_APPLIED
                stockBySku.forEach((sku, quantity) -> orders.insertStockRequest(sku, orderId, plan.commandId(), quantity));
                orders.updateStockStatus(orderId, "NOT_APPLIED", null);
            }
            orders.markPaid(orderId, plan.payable(), paidAt);

            // 결제한 AI 조합은 임시 저장 탭에서 뺀다 (장바구니 결제·바로 구매 모두). 저장한 조합은 그대로
            List<String> paidAiCombinations = plan.groups().stream()
                    .filter(g -> AI_COMBINATION.equals(g.kind()))
                    .map(Group::sourceCombinationId)
                    .distinct()
                    .toList();
            saved.markPurchasedDraftsDeleted(userId, paidAiCombinations);

            if (plan.fromCart()) {
                // 결제한 묶음은 품절 줄까지 통째로 삭제 상태로 (행은 남긴다, 공통 규격 삭제 처리)
                carts.deleteItemsOfEntries(plan.paidEntryIds());
                carts.deleteEntries(plan.paidEntryIds());
                carts.bumpVersion(cartId);
            }

            T response = toResponse.apply(new PaidResult(orderId, paidAt, purchased));
            List<String> purchasedIds = purchased.stream()
                    .map(OrderDto.PurchasedCombinationRef::purchaseCombinationId)
                    .toList();
            outbox.orderPaid(orderId, userId, paidAt, purchasedIds);
            receipts.insert(userId, plan.commandId(), plan.commandType(), plan.requestHash(),
                    json.writeValueAsString(response));
            return response;
        });
    }

    // ------------------------------------------------------------------ 재고 검증 모드 (inventory-test, WBS 2.6.6.3)

    /** 재고 검증 모드에서만 읽는 모의 결제 결과 헤더. FAIL이면 모의 결제가 실패한다. 공개 결제에서는 읽지 않는다. */
    static final String MOCK_PAYMENT_HEADER = "X-Mock-Payment";

    /**
     * 재고 검증 모드 결제 (명세 API-CAT-I04, WBS 2.6.6.3).
     * ① 주문 PENDING·예약 명령 ID를 먼저 커밋 → ② RESERVE → ③ 모의 결제
     * → ④ 성공: 확정 명령 ID 저장 → COMMIT, COMMITTED 확인 후에만 주문 완료 기록(save)
     *   실패: 해제 명령 ID 저장 → RELEASE, RELEASED 확인 후 주문 FAILED.
     * 명령 ID는 단계마다 새로 만들고 호출 전에 저장한다. 응답이 없으면 InventoryClient가 같은 ID로 다시 확인한다.
     * 그래도 모르면 주문을 PENDING으로 두고 503을 준다 (재고를 임의로 해제하지 않는다. 같은 키 재요청은 409 COMMAND_IN_PROGRESS).
     * 재고 부족·결제 실패는 실패 영수증을 남겨 같은 키 재요청에 같은 오류를 준다.
     */
    private <T> T payWithStock(InventoryClient stock, Plan plan, Class<T> responseType,
                               Function<PaidResult, T> toResponse) {
        Map<String, Integer> bySku = stockBySku(plan.groups());
        String userId = plan.userId();
        String cartId = Ids.cartId(userId);
        String orderId = Ids.newId();

        // ① 호출 전에 주문 PENDING과 예약 명령 ID를 커밋한다
        String reserveId = Ids.newId();
        Optional<T> replay = inTx(status -> {
            carts.lockCart(cartId, userId);
            Optional<T> done = replayIfDone(userId, plan.commandId(), plan.commandType(), plan.requestHash(),
                    responseType);
            if (done.isPresent()) {
                return done;
            }
            // 같은 키 확인 뒤에 검사한다: 이미 끝난 같은 키 요청은 그 사이 품절 변화로 SKU 수가 달라져도 처음 응답을 받는다
            if (bySku.size() != 1) { // 명세 CAT-I04: 주문당 검증용 SKU 1종
                throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, "재고 검증 모드는 상품(SKU) 1종만 결제할 수 있어요.");
            }
            if (plan.fromCart() && !plan.fingerprint().equals(currentFingerprint(cartId, plan.paidEntryIds()))) {
                throw new BusinessException(OrderErrorCode.CART_CHANGED);
            }
            Map.Entry<String, Integer> only = bySku.entrySet().iterator().next();
            orders.insertPendingOrder(orderId, userId, plan.commandId(), plan.requestHash(), plan.checkoutSource(),
                    Times.now());
            orders.insertStockRequest(only.getKey(), orderId, reserveId, only.getValue());
            orders.updateStockStep(orderId, reserveId, "RESERVE_REQUESTED", null);
            return Optional.<T>empty();
        });
        if (replay.isPresent()) {
            return replay.get();
        }
        String sku = bySku.keySet().iterator().next();
        int quantity = bySku.get(sku);

        // ② 예약. 거절되면 재고는 그대로이므로 주문만 실패로 끝낸다.
        //    거절(503 INVENTORY_NOT_READY 포함)도 실패 영수증을 남기므로 같은 키로는 같은 오류가 돌아온다.
        //    응답을 받은 뒤 다시 결제하려면 새 Idempotency-Key가 필요하다 (명세: 버튼을 누를 때마다 새 키)
        InventoryClient.Result reserved;
        try {
            reserved = stock.send(reserveId, orderId, InventoryClient.Operation.RESERVE, sku, quantity);
        } catch (InventoryClient.Rejected e) {
            throw failOrder(plan, orderId, "FAILED", null,
                    "SKU_NOT_FOUND".equals(e.code()) ? OrderErrorCode.PRODUCT_NOT_FOUND : OrderErrorCode.CHECKOUT_NOT_READY);
        } catch (InventoryClient.Unknown e) {
            throw stuck(orderId, reserveId, "RESERVE", e);
        }
        if (!"RESERVED".equals(reserved.status())) { // INSUFFICIENT·SOLD_OUT: 줄지 않았으므로 해제할 것도 없다
            throw failOrder(plan, orderId, reserved.status(), reserved.inventoryVersion(), OrderErrorCode.INSUFFICIENT_STOCK);
        }
        step(orderId, reserveId, "RESERVED", reserved.inventoryVersion());

        // ③ 모의 결제 → 실패면 예약한 수량 전부 해제
        if (mockPaymentFails()) {
            String releaseId = Ids.newId();
            step(orderId, releaseId, "RELEASE_REQUESTED", null);
            InventoryClient.Result released = settle(stock, releaseId, orderId, InventoryClient.Operation.RELEASE,
                    sku, quantity, "RELEASED");
            log.info("모의 결제 실패 → 재고 해제 order={} sku={} quantity={} available={}", orderId, sku, quantity,
                    released.availableQuantity());
            throw failOrder(plan, orderId, "RELEASED", released.inventoryVersion(), OrderErrorCode.PAYMENT_FAILED);
        }

        // ④ 확정을 확인한 뒤에만 주문 완료 기록.
        //    알려진 한계 (검증 전용): 장바구니 변경은 ①에서만 확인한다. 예약~저장 사이에 같은 묶음에 수량을 더 담으면
        //    save()가 묶음을 통째로 삭제 상태로 바꿔 더 담은 수량도 사라진다. 확정 뒤라 CART_CHANGED로 되돌리지 않는다.
        //    확정 뒤 save()가 DB 오류로 실패하면 재고는 COMMITTED, 주문은 PENDING으로 남고 같은 키는 409다 (stuck과 같이 수동 확인)
        String commitId = Ids.newId();
        step(orderId, commitId, "COMMIT_REQUESTED", null);
        InventoryClient.Result committed = settle(stock, commitId, orderId, InventoryClient.Operation.COMMIT,
                sku, quantity, "COMMITTED");
        step(orderId, commitId, "COMMITTED", committed.inventoryVersion());
        return save(plan, orderId, true, responseType, toResponse);
    }

    /** 확정·해제. 예약이 이미 잡혀 있으므로 결과를 모르거나 기대와 다르면 해제하지 않고 PENDING으로 둔다. */
    private InventoryClient.Result settle(InventoryClient stock, String commandId, String orderId,
                                          InventoryClient.Operation operation, String sku, int quantity,
                                          String expected) {
        InventoryClient.Result result;
        try {
            result = stock.send(commandId, orderId, operation, sku, quantity);
        } catch (InventoryClient.Rejected | InventoryClient.Unknown e) {
            throw stuck(orderId, commandId, operation.name(), e);
        }
        if (!expected.equals(result.status())) {
            throw stuck(orderId, commandId, operation.name(),
                    new IllegalStateException("예상 " + expected + ", 받은 " + result.status()));
        }
        return result;
    }

    private void step(String orderId, String commandId, String stockStatus, Long inventoryVersion) {
        inTx(status -> {
            orders.updateStockStep(orderId, commandId, stockStatus, inventoryVersion);
            return null;
        });
    }

    /** 재고 부족·결제 실패로 끝남: 재고 결과·주문 FAILED·실패 영수증을 한 트랜잭션에 남긴다. */
    private BusinessException failOrder(Plan plan, String orderId, String stockStatus, Long inventoryVersion,
                                        OrderErrorCode code) {
        inTx(status -> {
            orders.updateStockStatus(orderId, stockStatus, inventoryVersion);
            orders.markFailed(orderId);
            receipts.insert(plan.userId(), plan.commandId(), plan.commandType(), plan.requestHash(),
                    json.writeValueAsString(ErrorResponse.of(code)));
            return null;
        });
        return new BusinessException(code);
    }

    /** 상품 서비스 결과를 모름: 주문은 PENDING, 재고 기록은 마지막 *_REQUESTED와 명령 ID로 남는다. */
    private static BusinessException stuck(String orderId, String commandId, String operation, Exception cause) {
        log.error("재고 {} 결과 확인 실패 → 주문을 PENDING으로 둔다 (해제하지 않음) order={} command={}",
                operation, orderId, commandId, cause);
        return new BusinessException(OrderErrorCode.CHECKOUT_NOT_READY, "재고 처리 결과를 확인하지 못했어요.", cause);
    }

    private static boolean mockPaymentFails() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            return "FAIL".equalsIgnoreCase(attrs.getRequest().getHeader(MOCK_PAYMENT_HEADER));
        }
        return false;
    }

    /**
     * 결제 트랜잭션 실행. DB·트랜잭션 오류는 503 CHECKOUT_NOT_READY (팀 명세 ORD-011·012 "저장 불가").
     * 공개 결제: 트랜잭션이 되돌아가 주문·영수증이 남지 않으므로, 같은 Idempotency-Key로 다시 보내면 처음부터 처리된다.
     * 재고 검증 모드: PENDING 주문을 먼저 커밋하므로 그 뒤 단계가 실패하면 주문이 PENDING으로 남아 같은 키는 409
     * COMMAND_IN_PROGRESS다 (처음부터 다시 처리되지 않는다).
     */
    private <T> T inTx(TransactionCallback<T> work) {
        try {
            return tx.execute(work);
        } catch (DataAccessException | TransactionException e) {
            log.error("결제 저장 실패 → 503 CHECKOUT_NOT_READY (주문·영수증은 남지 않음)", e);
            throw new BusinessException(OrderErrorCode.CHECKOUT_NOT_READY, null, e);
        }
    }

    /** 고른 묶음의 줄 목록 "줄 ID:상품:수량" (정렬). 담기·삭제·수량 변경이 있으면 달라진다. */
    private static List<String> fingerprint(List<CartRepository.ItemRow> items) {
        return items.stream().map(i -> i.cartItemId() + ":" + i.productId() + ":" + i.quantity()).sorted().toList();
    }

    private List<String> currentFingerprint(String cartId, List<String> entryIds) {
        Set<String> ids = new LinkedHashSet<>(entryIds);
        return fingerprint(carts.findItems(cartId).stream().filter(i -> ids.contains(i.entryId())).toList());
    }

    // ------------------------------------------------------------------ 그룹·줄 만들기

    /**
     * 결제는 대신 값으로 하지 않는다. 상품 서비스가 응답하지 않거나 판매 상태(soldOut)·판매가를 모르는 상품이 있으면
     * 503 CHECKOUT_NOT_READY (팀 명세 ORD-011·012). 판매가 미확인은 품절이 아니므로 SOLD_OUT으로 빼지 않는다.
     * 단, 품절로 확인된 상품은 결제에서 빠지므로 판매가가 없어도 막지 않고 SOLD_OUT으로 뺀다.
     */
    private Map<String, ProductInfo> findLive(List<String> productIds) {
        Map<String, ProductInfo> live = notReady(() -> catalog.findMany(new LinkedHashSet<>(productIds)));
        if (live.values().stream().anyMatch(p -> p.isSaleStatusUnknown() || (!p.isSoldOut() && p.isSalePriceUnknown()))) {
            throw new BusinessException(OrderErrorCode.CHECKOUT_NOT_READY);
        }
        return live;
    }

    /** 다른 서비스 장애(503 SERVICE_UNAVAILABLE)를 결제 API의 503 CHECKOUT_NOT_READY로 바꾼다. */
    private static <T> T notReady(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (BusinessException e) {
            if (e.getErrorCode() == OrderErrorCode.SERVICE_UNAVAILABLE) {
                throw new BusinessException(OrderErrorCode.CHECKOUT_NOT_READY, null, e);
            }
            throw e;
        }
    }

    /**
     * 품절·판매 종료(상품 서비스에 없음) 줄은 excluded(SOLD_OUT)로, 나머지는 지금 판매가로 결제 줄을 만든다.
     * 판매가·판매 상태 미확인은 findLive에서 이미 503으로 막았다.
     */
    private static List<PaidLine> priceLines(List<SourceLine> source, Map<String, ProductInfo> live,
                                             List<OrderDto.ExcludedItem> excluded) {
        List<PaidLine> lines = new ArrayList<>();
        for (SourceLine s : source) {
            ProductInfo p = live.get(s.productId());
            Integer unit = p == null ? null : p.salePrice();
            if (p == null || unit == null || p.isSoldOut()) {
                String sku = s.skuId() != null ? s.skuId() : (p != null ? p.skuOrProductId() : s.productId());
                excluded.add(new OrderDto.ExcludedItem(s.productId(), sku, s.quantity(), "SOLD_OUT"));
            } else {
                lines.add(new PaidLine(p.productId(), s.skuId() != null ? s.skuId() : p.skuOrProductId(),
                        p.name() == null ? "(이름 없음)" : p.name(), p.optionName(), p.firstImageUrl(),
                        s.role(), s.quantity(), unit, p.catalogVersionOrDefault()));
            }
        }
        return lines;
    }

    /** 조합 구성에 같은 상품이 두 줄 있으면 수량을 합친다 (역할은 앞 줄 것). */
    private static List<SourceLine> mergeSameProduct(List<SourceLine> lines) {
        Map<String, SourceLine> merged = new LinkedHashMap<>();
        for (SourceLine l : lines) {
            if (l.productId() == null || l.quantity() <= 0) {
                continue;
            }
            merged.merge(l.productId().trim(), new SourceLine(l.productId().trim(), l.skuId(), l.quantity(), l.role()),
                    (a, b) -> new SourceLine(a.productId(), a.skuId(), Math.min(a.quantity() + b.quantity(), 99),
                            a.role() != null ? a.role() : b.role()));
        }
        return new ArrayList<>(merged.values());
    }

    private List<Group> cartGroups(String userId, Prepared prepared, Map<String, ProductInfo> live,
                                   List<OrderDto.ExcludedItem> excluded) {
        Map<String, List<SourceLine>> linesByEntry = new LinkedHashMap<>();
        prepared.items().forEach(i -> linesByEntry.computeIfAbsent(i.entryId(), k -> new ArrayList<>())
                .add(new SourceLine(i.productId(), i.skuId(), i.quantity(), i.role())));

        List<Group> groups = new ArrayList<>();
        List<PaidLine> generalLines = new ArrayList<>();
        // 담은 순서(오래된 것부터)로 그룹을 만든다. findEntries는 최근 것부터라 뒤집는다
        List<CartRepository.EntryRow> entries = new ArrayList<>(prepared.entries());
        Collections.reverse(entries);
        for (CartRepository.EntryRow e : entries) {
            List<PaidLine> lines = priceLines(linesByEntry.getOrDefault(e.entryId(), List.of()), live, excluded);
            if (PRODUCT.equals(e.entryKind())) {
                generalLines.addAll(lines);
            } else if (!lines.isEmpty()) {
                // 구성 상품이 모두 품절이면 그룹·구매 조합을 만들지 않는다 (빠진 상품은 checkout_exclusion에 남음)
                groups.add(cartCombinationGroup(userId, e, lines));
            }
        }
        if (!generalLines.isEmpty()) {
            groups.add(new Group(PRODUCT, null, null, null, null, null, null, generalLines));
        }
        return groups;
    }

    /** 장바구니 조합 묶음의 인원·상황·대표 이미지. 보조 정보라 다른 서비스가 실패하면 비워 둔다. */
    private Group cartCombinationGroup(String userId, CartRepository.EntryRow e, List<PaidLine> lines) {
        String title = e.title() == null || e.title().isBlank() ? "이름 없는 조합" : e.title();
        Integer servings = null;
        String situation = null;
        String image = null;
        switch (e.entryKind()) {
            case AI_COMBINATION -> { // 조합 서비스 API-CMB-I01
                try {
                    Composition c = combinations.getSnapshot(e.sourceCombinationId(), userId);
                    servings = c.headcount();
                    situation = c.situationKey();
                    image = c.imageUrl();
                } catch (BusinessException ignored) {
                    // 조합이 지워졌거나 조합 서비스 장애 → 인원·상황 없이 기록
                }
            }
            case SAVED_COMBINATION -> {
                Optional<SavedCombinationRepository.GroupInfo> s = saved.findGroupInfo(e.sourceCombinationId());
                if (s.isPresent()) {
                    servings = s.get().servings();
                    situation = s.get().situationKey();
                    image = s.get().imageUrl();
                }
            }
            case "REORDER" -> {
                Optional<OrderRepository.PurchasedInfo> p = orders.findPurchasedInfo(e.sourceCombinationId());
                if (p.isPresent()) {
                    servings = p.get().servings();
                    situation = p.get().situationCode();
                    image = p.get().imageUrl();
                }
            }
            case "FEED" -> { // 커뮤니티 API-COM-I01 imageUrl·servings. 이미지가 없으면 첫 줄 상품 이미지
                try {
                    Composition f = community.getFeedComposition(e.sourcePostId());
                    image = f.imageUrl();
                    servings = f.headcount();
                } catch (BusinessException ignored) {
                    // 피드 삭제·커뮤니티 장애
                }
            }
            default -> { }
        }
        return new Group(e.entryKind(), e.sourceCombinationId(), e.sourcePostId(), title, servings, situation,
                image, lines);
    }

    private static long payableOf(List<Group> groups) {
        return groups.stream().flatMap(g -> g.lines().stream()).mapToLong(PaidLine::total).sum();
    }

    /** checkout_stock_result PK가 (sku_id, order_id)라 같은 SKU는 그룹을 넘어 합친다. */
    private static Map<String, Integer> stockBySku(List<Group> groups) {
        Map<String, Integer> result = new LinkedHashMap<>();
        groups.forEach(g -> g.lines().forEach(l -> result.merge(l.skuId(), l.quantity(), Integer::sum)));
        return result;
    }

    // ------------------------------------------------------------------ 멱등

    private static String checkKey(String key) {
        if (key == null || key.isBlank()) {
            throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, "Idempotency-Key 헤더가 필요해요.");
        }
        String trimmed = key.trim();
        if (trimmed.length() > 64) {
            throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, "Idempotency-Key가 너무 길어요 (64자 이하, uuid 권장).");
        }
        return trimmed;
    }

    /**
     * 잠금 안에서 부른다.
     * ① command_receipt가 있으면: API·본문 해시가 다르면 422 COMMAND_PAYLOAD_MISMATCH,
     *    같으면 처음 응답(성공이면 그대로, 예전 버전이 남긴 실패 기록이면 같은 오류)
     * ② 같은 키 주문이 PENDING이면 409 COMMAND_IN_PROGRESS.
     *    결제 저장이 한 트랜잭션이라 지금은 PENDING이 커밋되지 않는다. 같은 키 동시 요청은 사용자 잠금에서 기다렸다가
     *    ①로 처음 응답을 받는다. 이 분기는 예전 방식(PENDING 먼저 커밋)으로 남은 주문과,
     *    재고 검증 모드(payWithStock)에서 재고 처리 중이거나 결과를 확인하지 못한 주문에 걸린다.
     */
    private <T> Optional<T> replayIfDone(String userId, String commandId, String commandType, String requestHash,
                                         Class<T> responseType) {
        Optional<CommandReceiptRepository.Receipt> receipt = receipts.find(userId, commandId);
        if (receipt.isPresent()) {
            CommandReceiptRepository.Receipt r = receipt.get();
            if (!commandType.equals(r.commandType()) || !requestHash.equals(r.requestHash())) {
                throw new BusinessException(OrderErrorCode.COMMAND_PAYLOAD_MISMATCH);
            }
            JsonNode savedResponse = json.readTree(r.responsePayload());
            if (savedResponse.has("code")) { // 실패로 끝난 요청 → 처음 오류를 다시 준다
                OrderErrorCode code = parseErrorCode(savedResponse.get("code").asString());
                String message = savedResponse.has("message") ? savedResponse.get("message").asString() : code.message();
                throw new BusinessException(code, message);
            }
            return Optional.of(json.treeToValue(savedResponse, responseType));
        }
        Optional<OrderRepository.OrderHead> order = orders.findByCommand(userId, commandId);
        if (order.isPresent() && "PENDING".equals(order.get().status())) {
            throw new BusinessException(OrderErrorCode.COMMAND_IN_PROGRESS); // 예전 방식으로 남은 주문
        }
        return Optional.empty();
    }

    private static OrderErrorCode parseErrorCode(String name) {
        if (name == null || name.isBlank()) {
            return OrderErrorCode.INTERNAL_ERROR;
        }
        try {
            return OrderErrorCode.valueOf(name);
        } catch (IllegalArgumentException e) {
            return OrderErrorCode.INTERNAL_ERROR;
        }
    }

    /** 공통 규격: UTC 초 단위 (예: 2026-12-19T02:25:26Z). */
    private static String format(OffsetDateTime t) {
        return Times.iso(t);
    }
}

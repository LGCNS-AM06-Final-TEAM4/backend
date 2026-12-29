package com.yorijori.order.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 주문 기록 읽기·쓰기: purchase_order, order_group, order_line,
 * checkout_exclusion, checkout_stock_result, purchased_combination.
 * 읽기: ORD-003(다시 담기), ORD-013(주문 내역), ORD-014(결제 결과). 쓰기: ORD-011·012 결제.
 * 021·I02·I03 조회는 여기에 추가한다.
 * FK가 checkout_stock_result → purchase_order 하나뿐이라 나머지 연결은 쓰는 쪽(CheckoutService)이 지킨다.
 */
@Repository
public class OrderRepository {

    public record OrderHead(String orderId, String userId, String status) {}

    /** purchaseCombinationId: 조합 그룹이면 그 그룹의 구매 조합 ID (PRODUCT 그룹이면 null). */
    public record GroupRow(String orderGroupId, String groupKind, String title, String purchaseCombinationId) {}

    public record LineRow(String orderGroupId, String productId, String skuId, int quantity, String role) {}

    /** 품절 등으로 결제에서 빠진 상품. 어느 그룹 소속인지는 DDL에 없다. */
    public record ExclusionRow(String productId, String skuId, int quantity) {}

    private final JdbcClient jdbc;

    public OrderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<OrderHead> findOrder(String orderId) {
        return jdbc.sql("SELECT order_id, user_id, status FROM purchase_order WHERE order_id = :id")
                .param("id", orderId)
                .query((rs, i) -> new OrderHead(rs.getString("order_id"), rs.getString("user_id"), rs.getString("status")))
                .optional();
    }

    public List<GroupRow> findGroups(String orderId) {
        return jdbc.sql("""
                        SELECT g.order_group_id, g.group_kind, g.title_snapshot, pc.purchase_combination_id
                          FROM order_group g
                          LEFT JOIN purchased_combination pc ON pc.order_group_id = g.order_group_id
                         WHERE g.order_id = :id
                         ORDER BY g.order_group_id
                        """)
                .param("id", orderId)
                .query((rs, i) -> new GroupRow(rs.getString("order_group_id"), rs.getString("group_kind"),
                        rs.getString("title_snapshot"), rs.getString("purchase_combination_id")))
                .list();
    }

    public List<LineRow> findLines(String orderId) {
        return jdbc.sql("""
                        SELECT l.order_group_id, l.product_id, l.sku_id, l.quantity, l.role
                          FROM order_line l
                          JOIN order_group g ON g.order_group_id = l.order_group_id
                         WHERE g.order_id = :id
                         ORDER BY l.order_group_id, l.order_line_id
                        """)
                .param("id", orderId)
                .query((rs, i) -> new LineRow(rs.getString("order_group_id"), rs.getString("product_id"),
                        rs.getString("sku_id"), rs.getInt("quantity"), rs.getString("role")))
                .list();
    }

    public List<ExclusionRow> findExclusions(String orderId) {
        return jdbc.sql("""
                        SELECT product_id, sku_id, quantity FROM checkout_exclusion
                         WHERE order_id = :id ORDER BY exclusion_id
                        """)
                .param("id", orderId)
                .query((rs, i) -> new ExclusionRow(rs.getString("product_id"), rs.getString("sku_id"),
                        rs.getInt("quantity")))
                .list();
    }

    // ------------------------------------------------------------------ 결제 (ORD-011·012)

    /** 다시 담기로 담긴 조합(REORDER)의 원래 구매 조합 정보. 결제할 때 그룹 스냅샷으로 옮긴다. */
    public record PurchasedInfo(String title, Integer servings, String imageUrl, String situationCode) {}

    /** 같은 사용자·같은 Idempotency-Key의 주문 (DDL에 UNIQUE가 없어 잠금 안에서 먼저 찾는다). */
    public Optional<OrderHead> findByCommand(String userId, String commandId) {
        return jdbc.sql("""
                        SELECT order_id, user_id, status FROM purchase_order
                         WHERE user_id = :userId AND command_id = :commandId
                         ORDER BY created_at DESC LIMIT 1
                        """)
                .param("userId", userId)
                .param("commandId", commandId)
                .query((rs, i) -> new OrderHead(rs.getString("order_id"), rs.getString("user_id"), rs.getString("status")))
                .optional();
    }

    public Optional<PurchasedInfo> findPurchasedInfo(String purchaseCombinationId) {
        return jdbc.sql("""
                        SELECT title, servings, image_url, situation_code FROM purchased_combination
                         WHERE purchase_combination_id = :id
                        """)
                .param("id", purchaseCombinationId)
                .query((rs, i) -> new PurchasedInfo(rs.getString("title"), (Integer) rs.getObject("servings"),
                        rs.getString("image_url"), rs.getString("situation_code")))
                .optional();
    }

    /**
     * status PENDING으로 넣고 같은 트랜잭션에서 markPaid로 PAID가 된다 (결제 저장은 한 트랜잭션).
     * 결제 금액·시각은 markPaid에서 채운다.
     */
    public void insertPendingOrder(String orderId, String userId, String commandId, String requestHash,
                                   String checkoutSource, OffsetDateTime createdAt) {
        jdbc.sql("""
                        INSERT INTO purchase_order
                               (order_id, user_id, command_id, request_hash, checkout_source, status, created_at)
                        VALUES (:orderId, :userId, :commandId, :hash, :source, 'PENDING', :createdAt)
                        """)
                .param("orderId", orderId)
                .param("userId", userId)
                .param("commandId", commandId)
                .param("hash", requestHash)
                .param("source", checkoutSource)
                .param("createdAt", createdAt)
                .update();
    }

    /** SKU별 1행 (PK sku_id, order_id). 같은 SKU는 부르는 쪽에서 수량을 합쳐 온다. */
    public void insertStockRequest(String skuId, String orderId, String commandId, int quantity) {
        jdbc.sql("""
                        INSERT INTO checkout_stock_result (sku_id, order_id, command_id, quantity, status)
                        VALUES (:sku, :orderId, :commandId, :quantity, 'REQUESTED')
                        """)
                .param("sku", skuId)
                .param("orderId", orderId)
                .param("commandId", commandId)
                .param("quantity", quantity)
                .update();
    }

    /** 재고 결과 반영. 공개 주문은 재고를 바꾸지 않으므로 NOT_APPLIED (API-CAT-I04는 격리 테스트 전용). */
    public void updateStockStatus(String orderId, String status, Long inventoryVersion) {
        jdbc.sql("""
                        UPDATE checkout_stock_result
                           SET status = :status, source_inventory_version = :version, updated_at = now()
                         WHERE order_id = :orderId
                        """)
                .param("status", status)
                .param("version", inventoryVersion)
                .param("orderId", orderId)
                .update();
    }

    /**
     * 재고 검증 모드(inventory-test)의 단계 기록. 다음 명령 ID를 상품 서비스 호출 전에 저장해 두어,
     * 응답을 못 받으면 같은 ID로 다시 확인할 수 있게 한다.
     * status: RESERVE_REQUESTED → RESERVED → COMMIT_REQUESTED → COMMITTED, 결제 실패 시 RELEASE_REQUESTED → RELEASED.
     */
    public void updateStockStep(String orderId, String commandId, String status, Long inventoryVersion) {
        jdbc.sql("""
                        UPDATE checkout_stock_result
                           SET command_id = :commandId, status = :status, source_inventory_version = :version,
                               updated_at = now()
                         WHERE order_id = :orderId
                        """)
                .param("commandId", commandId)
                .param("status", status)
                .param("version", inventoryVersion)
                .param("orderId", orderId)
                .update();
    }

    public void insertGroup(String orderGroupId, String orderId, String groupKind, String sourceCombinationId,
                            String sourcePostId, String title, Integer servings, String situationKey) {
        jdbc.sql("""
                        INSERT INTO order_group
                               (order_group_id, order_id, group_kind, source_combination_id, source_post_id,
                                title_snapshot, servings_snapshot, situation_key_snapshot)
                        VALUES (:id, :orderId, :kind, :combinationId, :postId, :title, :servings, :situation)
                        """)
                .param("id", orderGroupId)
                .param("orderId", orderId)
                .param("kind", groupKind)
                .param("combinationId", sourceCombinationId)
                .param("postId", sourcePostId)
                .param("title", title)
                .param("servings", servings)
                .param("situation", situationKey)
                .update();
    }

    /** 결제된 줄. 구매 당시 이름·이미지·가격을 고정한다. 금액은 NUMERIC(14,2)에 소수 없이. */
    public void insertLine(String orderLineId, String orderGroupId, String productId, String skuId, String name,
                           String optionName, String imageUrl, String role, int quantity, long unitPrice,
                           long lineTotal, String catalogVersion) {
        jdbc.sql("""
                        INSERT INTO order_line
                               (order_line_id, order_group_id, product_id, sku_id, product_name_snapshot,
                                option_name_snapshot, image_url_snapshot, role, quantity, unit_price_krw,
                                paid_line_total_krw, catalog_version)
                        VALUES (:id, :groupId, :productId, :skuId, :name, :option, :image, :role, :quantity,
                                :unitPrice, :lineTotal, :catalogVersion)
                        """)
                .param("id", orderLineId)
                .param("groupId", orderGroupId)
                .param("productId", productId)
                .param("skuId", skuId)
                .param("name", name)
                .param("option", optionName)
                .param("image", imageUrl)
                .param("role", role)
                .param("quantity", quantity)
                .param("unitPrice", unitPrice)
                .param("lineTotal", lineTotal)
                .param("catalogVersion", catalogVersion)
                .update();
    }

    /** 결제에서 빠진 상품. 그룹 컬럼이 없다. */
    public void insertExclusion(String exclusionId, String orderId, String productId, String skuId, int quantity,
                                String reasonCode) {
        jdbc.sql("""
                        INSERT INTO checkout_exclusion (exclusion_id, order_id, product_id, sku_id, quantity, reason_code)
                        VALUES (:id, :orderId, :productId, :skuId, :quantity, :reason)
                        """)
                .param("id", exclusionId)
                .param("orderId", orderId)
                .param("productId", productId)
                .param("skuId", skuId)
                .param("quantity", quantity)
                .param("reason", reasonCode)
                .update();
    }

    /** 조합 그룹마다 1개. title NOT NULL. */
    public void insertPurchasedCombination(String purchaseCombinationId, String orderGroupId, String userId,
                                           String title, Integer servings, String imageUrl, String situationCode,
                                           OffsetDateTime purchasedAt) {
        jdbc.sql("""
                        INSERT INTO purchased_combination
                               (purchase_combination_id, order_group_id, user_id, title, servings, image_url,
                                situation_code, purchased_at)
                        VALUES (:id, :groupId, :userId, :title, :servings, :image, :situation, :purchasedAt)
                        """)
                .param("id", purchaseCombinationId)
                .param("groupId", orderGroupId)
                .param("userId", userId)
                .param("title", title)
                .param("servings", servings)
                .param("image", imageUrl)
                .param("situation", situationCode)
                .param("purchasedAt", purchasedAt)
                .update();
    }

    public void markPaid(String orderId, long paidTotal, OffsetDateTime paidAt) {
        jdbc.sql("""
                        UPDATE purchase_order SET status = 'PAID', paid_total_krw = :total, paid_at = :paidAt
                         WHERE order_id = :orderId AND status = 'PENDING'
                        """)
                .param("total", paidTotal)
                .param("paidAt", paidAt)
                .param("orderId", orderId)
                .update();
    }

    /** 재고 검증 모드에서 재고 부족·모의 결제 실패로 끝난 주문. PAID가 아니므로 주문 내역·결과 조회에 나오지 않는다. */
    public void markFailed(String orderId) {
        jdbc.sql("UPDATE purchase_order SET status = 'FAILED' WHERE order_id = :orderId AND status = 'PENDING'")
                .param("orderId", orderId)
                .update();
    }

    // ------------------------------------------------------------------ 결제 결과 (ORD-014)

    /** 주문 머리글. paidAt은 PAID일 때만 있다. */
    public record OrderSummary(String orderId, String userId, String status, java.math.BigDecimal paidTotal,
                               OffsetDateTime paidAt) {}

    public record PurchasedRef(String purchaseCombinationId, String title) {}

    /** 결제된 줄 (주문 당시 스냅숏). 그룹 순서 → 줄 순서. */
    public record DetailLine(String groupKind, String productId, String skuId, String name, String optionName,
                             String imageUrl, java.math.BigDecimal unitPrice, int quantity,
                             java.math.BigDecimal lineTotal) {}

    public Optional<OrderSummary> findSummary(String orderId) {
        return jdbc.sql("""
                        SELECT order_id, user_id, status, paid_total_krw, paid_at
                          FROM purchase_order
                         WHERE order_id = :id
                        """)
                .param("id", orderId)
                .query((rs, i) -> new OrderSummary(rs.getString("order_id"), rs.getString("user_id"),
                        rs.getString("status"), rs.getBigDecimal("paid_total_krw"),
                        rs.getObject("paid_at", OffsetDateTime.class)))
                .optional();
    }

    public List<DetailLine> findDetailLines(String orderId) {
        return jdbc.sql("""
                        SELECT g.group_kind, l.product_id, l.sku_id, l.product_name_snapshot, l.option_name_snapshot,
                               l.image_url_snapshot, l.unit_price_krw, l.quantity, l.paid_line_total_krw
                          FROM order_group g
                          JOIN order_line l ON l.order_group_id = g.order_group_id
                         WHERE g.order_id = :id
                         ORDER BY g.order_group_id, l.order_line_id
                        """)
                .param("id", orderId)
                .query((rs, i) -> new DetailLine(rs.getString("group_kind"), rs.getString("product_id"),
                        rs.getString("sku_id"), rs.getString("product_name_snapshot"),
                        rs.getString("option_name_snapshot"), rs.getString("image_url_snapshot"),
                        rs.getBigDecimal("unit_price_krw"), rs.getInt("quantity"),
                        rs.getBigDecimal("paid_line_total_krw")))
                .list();
    }

    /** 여러 주문의 구매 조합 ID (ORD-013 purchaseCombinationIds). 그룹 순서. */
    /** 조합 그룹별 구매 조합 ID (order_group_id → purchase_combination_id). */
    public java.util.Map<String, String> findPurchasedIdsByGroup(java.util.Collection<String> groupIds) {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        if (groupIds.isEmpty()) {
            return out;
        }
        jdbc.sql("SELECT order_group_id, purchase_combination_id FROM purchased_combination WHERE order_group_id IN (:ids)")
                .param("ids", groupIds)
                .query((rs, i) -> out.put(rs.getString("order_group_id"), rs.getString("purchase_combination_id")))
                .list();
        return out;
    }

    /** 이 주문에서 만든 구매 조합. 그룹을 만든 순서(order_group_id ULID 순). */
    public List<PurchasedRef> findPurchasedRefs(String orderId) {
        return jdbc.sql("""
                        SELECT pc.purchase_combination_id, pc.title
                          FROM purchased_combination pc
                          JOIN order_group g ON g.order_group_id = pc.order_group_id
                         WHERE g.order_id = :id
                         ORDER BY g.order_group_id
                        """)
                .param("id", orderId)
                .query((rs, i) -> new PurchasedRef(rs.getString("purchase_combination_id"), rs.getString("title")))
                .list();
    }

    // ------------------------------------------------------------------ 주문 내역 (ORD-013)

    /** 주문 내역 표시 항목 하나: 주문의 일반 상품 묶음 전체(itemKey "0") 또는 조합 묶음 하나(itemKey "1" + order_group_id). */
    public record HistoryItemRow(String orderId, OffsetDateTime paidAt, String itemKey) {}

    /** 주문 내역 화면용 줄: 그룹 정보 + 그 그룹의 줄 하나. 그룹 순서(order_group_id) → 줄 순서(order_line_id). */
    public record HistoryLineRow(String orderId, String orderGroupId, String groupKind, String titleSnapshot,
                                 String combinationImageUrl, String productName, String productImageUrl,
                                 String role, java.math.BigDecimal lineTotal) {}

    /**
     * PAID 주문의 표시 항목을 결제 최신순(paid_at DESC, order_id DESC), 같은 주문 안은 일반 상품 → 조합(그룹 순) 순서로 limit개.
     * 결제 줄이 있는 그룹만 항목이 된다. cursor(이전 페이지 마지막 항목)가 있으면 그 뒤부터.
     */
    public List<HistoryItemRow> findHistoryItems(String userId, OffsetDateTime afterPaidAt, String afterOrderId,
                                                 String afterKey, int limit) {
        String after = afterPaidAt == null ? "" : """
                   AND ((paid_at, order_id) < (:afterAt, :afterId)
                        OR ((paid_at, order_id) = (:afterAt, :afterId) AND item_key > :afterKey))
                """;
        var spec = jdbc.sql("""
                        SELECT order_id, paid_at, item_key FROM (
                            SELECT DISTINCT o.order_id, o.paid_at,
                                   CASE WHEN g.group_kind = 'PRODUCT' THEN '0' ELSE '1' || g.order_group_id END AS item_key
                              FROM purchase_order o
                              JOIN order_group g ON g.order_id = o.order_id
                             WHERE o.user_id = :userId AND o.status = 'PAID'
                               AND EXISTS (SELECT 1 FROM order_line l WHERE l.order_group_id = g.order_group_id)
                        ) it
                         WHERE true
                        """ + after + """
                         ORDER BY paid_at DESC, order_id DESC, item_key ASC
                         LIMIT :limit
                        """)
                .param("userId", userId).param("limit", limit);
        if (afterPaidAt != null) {
            spec = spec.param("afterAt", afterPaidAt).param("afterId", afterOrderId).param("afterKey", afterKey);
        }
        return spec.query((rs, i) -> new HistoryItemRow(rs.getString("order_id"),
                        rs.getObject("paid_at", OffsetDateTime.class), rs.getString("item_key")))
                .list();
    }

    public List<HistoryLineRow> findHistoryLines(java.util.Collection<String> orderIds) {
        if (orderIds.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("""
                        SELECT g.order_id, g.order_group_id, g.group_kind, g.title_snapshot,
                               pc.image_url AS combination_image, l.product_name_snapshot, l.image_url_snapshot,
                               l.role, l.paid_line_total_krw
                          FROM order_group g
                          JOIN order_line l ON l.order_group_id = g.order_group_id
                          LEFT JOIN purchased_combination pc ON pc.order_group_id = g.order_group_id
                         WHERE g.order_id IN (:ids)
                         ORDER BY g.order_id, g.order_group_id, l.order_line_id
                        """)
                .param("ids", orderIds)
                .query((rs, i) -> new HistoryLineRow(rs.getString("order_id"), rs.getString("order_group_id"),
                        rs.getString("group_kind"), rs.getString("title_snapshot"), rs.getString("combination_image"),
                        rs.getString("product_name_snapshot"), rs.getString("image_url_snapshot"),
                        rs.getString("role"), rs.getBigDecimal("paid_line_total_krw")))
                .list();
    }
}

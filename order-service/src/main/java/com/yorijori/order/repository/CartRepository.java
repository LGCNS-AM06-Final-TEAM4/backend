package com.yorijori.order.repository;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.OrderErrorCode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 장바구니 테이블 접근: cart, cart_entry, cart_item (팀 ERD 그대로).
 *
 * DDL에 FK·UNIQUE·CHECK가 없으므로 이 클래스를 쓰는 쪽이 지킨다.
 * - 바꾸는 작업은 모두 lockCart()로 사용자 잠금을 먼저 잡는다
 * - 삭제는 행을 지우지 않고 deleted_at을 기록한다 (팀 명세 ORD-008·009·010). 조회·개수는 삭제 상태 행을 뺀다
 * - 장바구니 내용이 바뀌면 bumpVersion(). version은 API에 내보내지 않고 결제 중 변경 감지에만 쓴다
 * - cart_entry.selected는 쓰지 않는다 (팀 API 명세서 v1.0 DB-35: 선택은 요청마다 ID로 받음)
 */
@Repository
public class CartRepository {

    /** 장바구니 상품 줄 + 그 줄이 속한 entry 정보. */
    public record ItemRow(String cartItemId, String entryId, String entryKind, String productId, String skuId,
                          int quantity, String role, String productPayload) {}

    /** 장바구니 entry 한 줄. sourceId 계산은 CartService가 한다. */
    public record EntryRow(String entryId, String entryKind, String sourceCombinationId, String sourcePostId,
                           String title, boolean selected) {}

    /** 소유권 확인용: 줄이 어느 장바구니(=사용자)의 어느 entry에 있는지. */
    public record ItemOwner(String cartItemId, String entryId, String cartId, String productId, int quantity) {}

    public record EntryOwner(String entryId, String cartId, String entryKind) {}

    public record GeneralLine(String entryId, String cartItemId, String skuId, int quantity) {}

    private final JdbcClient jdbc;

    public CartRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ cart (머리글·잠금·버전)

    /**
     * 사용자 잠금. 장바구니가 없으면 만들고(cart_id = cart_{userId}라 PK로 1개만 생김),
     * 그 행을 FOR UPDATE로 잠근 뒤 지금 version을 돌려준다. 트랜잭션 안에서만 부른다.
     * 탈퇴 상태(withdrawal_state)인 사용자면 401로 막는다. 탈퇴 처리도 이 행을 잠그므로, 잠금을 얻은 뒤 확인하면
     * 진행 중이던 요청과 탈퇴가 겹쳐도 탈퇴 뒤에 장바구니·결제가 바뀌지 않는다.
     */
    public long lockCart(String cartId, String userId) {
        jdbc.sql("""
                        INSERT INTO cart (cart_id, user_id) VALUES (:cartId, :userId)
                        ON CONFLICT (cart_id) DO NOTHING
                        """)
                .param("cartId", cartId)
                .param("userId", userId)
                .update();
        long version = jdbc.sql("SELECT version FROM cart WHERE cart_id = :cartId FOR UPDATE")
                .param("cartId", cartId)
                .query(Long.class)
                .single();
        boolean withdrawn = Boolean.TRUE.equals(
                jdbc.sql("SELECT EXISTS (SELECT 1 FROM withdrawal_state WHERE user_id = :userId)")
                        .param("userId", userId)
                        .query(Boolean.class)
                        .single());
        if (withdrawn) {
            throw new BusinessException(OrderErrorCode.UNAUTHORIZED);
        }
        return version;
    }

    /** 장바구니가 바뀌었음을 표시하고 새 version을 돌려준다. */
    public long bumpVersion(String cartId) {
        return jdbc.sql("""
                        UPDATE cart SET version = version + 1, updated_at = now()
                         WHERE cart_id = :cartId
                        RETURNING version
                        """)
                .param("cartId", cartId)
                .query(Long.class)
                .single();
    }

    /** 잠그지 않고 지금 version만 본다. 장바구니가 아직 없으면 0. */
    public long currentVersion(String cartId) {
        return jdbc.sql("SELECT version FROM cart WHERE cart_id = :cartId")
                .param("cartId", cartId)
                .query(Long.class)
                .optional()
                .orElse(0L);
    }

    // ------------------------------------------------------------------ 담기 (ORD-001·002·003)

    /**
     * 같은 상품·같은 옵션(SKU)의 일반 상품(PRODUCT) entry 줄 (ORD-001 "이미 담긴 같은 옵션이면 수량을 1 늘린다").
     * 같은 상품이라도 SKU가 다르면 다른 줄이다. 잠금 안에서 불러야 중복 줄이 생기지 않는다.
     */
    public Optional<GeneralLine> findGeneralLine(String cartId, String productId, String skuId) {
        return jdbc.sql("""
                        SELECT e.entry_id, i.cart_item_id, i.sku_id, i.quantity
                          FROM cart_entry e
                          JOIN cart_item i ON i.entry_id = e.entry_id
                         WHERE e.cart_id = :cartId AND e.entry_kind = 'PRODUCT' AND i.product_id = :productId
                           AND COALESCE(i.sku_id, i.product_id) = :skuId
                           AND e.deleted_at IS NULL AND i.deleted_at IS NULL
                         ORDER BY e.entry_id
                         LIMIT 1
                        """)
                .param("cartId", cartId)
                .param("productId", productId)
                .param("skuId", skuId)
                .query((rs, i) -> new GeneralLine(rs.getString("entry_id"), rs.getString("cart_item_id"),
                        rs.getString("sku_id"), rs.getInt("quantity")))
                .optional();
    }

    public void insertEntry(String entryId, String cartId, String entryKind, String sourceCombinationId,
                            String sourcePostId, String title) {
        jdbc.sql("""
                        INSERT INTO cart_entry
                               (entry_id, cart_id, entry_kind, source_combination_id, source_post_id, title)
                        VALUES (:entryId, :cartId, :entryKind, :sourceCombinationId, :sourcePostId, :title)
                        """)
                .param("entryId", entryId)
                .param("cartId", cartId)
                .param("entryKind", entryKind)
                .param("sourceCombinationId", sourceCombinationId)
                .param("sourcePostId", sourcePostId)
                .param("title", title)
                .update();
    }

    /** productPayload: 담는 순간의 상품 정보 JSON (상품 서비스 장애 때 마지막 대신 값). */
    public void insertItem(String cartItemId, String entryId, String productId, String skuId, int quantity,
                           String role, String productPayload) {
        jdbc.sql("""
                        INSERT INTO cart_item
                               (cart_item_id, entry_id, product_id, sku_id, quantity, role, product_payload)
                        VALUES (:cartItemId, :entryId, :productId, :skuId, :quantity, :role, CAST(:payload AS jsonb))
                        """)
                .param("cartItemId", cartItemId)
                .param("entryId", entryId)
                .param("productId", productId)
                .param("skuId", skuId)
                .param("quantity", quantity)
                .param("role", role)
                .param("payload", productPayload)
                .update();
    }

    public void updateQuantity(String cartItemId, int quantity) {
        jdbc.sql("UPDATE cart_item SET quantity = :quantity WHERE cart_item_id = :id")
                .param("quantity", quantity)
                .param("id", cartItemId)
                .update();
    }

    // ------------------------------------------------------------------ 조회 (ORD-004·005·007)

    /** 최근 담은 entry부터. created_at이 같으면 entry_id(ULID, 만든 순서) 역순. */
    public List<EntryRow> findEntries(String cartId) {
        return jdbc.sql("""
                        SELECT entry_id, entry_kind, source_combination_id, source_post_id, title, selected
                          FROM cart_entry
                         WHERE cart_id = :cartId AND deleted_at IS NULL
                         ORDER BY created_at DESC, entry_id DESC
                        """)
                .param("cartId", cartId)
                .query((rs, i) -> new EntryRow(rs.getString("entry_id"), rs.getString("entry_kind"),
                        rs.getString("source_combination_id"), rs.getString("source_post_id"),
                        rs.getString("title"), rs.getBoolean("selected")))
                .list();
    }

    /** 장바구니의 모든 상품 줄. 한 entry 안에서는 담은 순서(cart_item_id ULID 순). */
    public List<ItemRow> findItems(String cartId) {
        return jdbc.sql("""
                        SELECT i.cart_item_id, i.entry_id, e.entry_kind, i.product_id, i.sku_id, i.quantity, i.role,
                               i.product_payload::text AS product_payload
                          FROM cart_entry e
                          JOIN cart_item i ON i.entry_id = e.entry_id
                         WHERE e.cart_id = :cartId AND e.deleted_at IS NULL AND i.deleted_at IS NULL
                         ORDER BY e.created_at DESC, e.entry_id DESC, i.cart_item_id
                        """)
                .param("cartId", cartId)
                .query((rs, i) -> new ItemRow(rs.getString("cart_item_id"), rs.getString("entry_id"),
                        rs.getString("entry_kind"), rs.getString("product_id"), rs.getString("sku_id"),
                        rs.getInt("quantity"), rs.getString("role"), rs.getString("product_payload")))
                .list();
    }

    public List<ItemRow> findItemsInEntry(String entryId) {
        return jdbc.sql("""
                        SELECT i.cart_item_id, i.entry_id, e.entry_kind, i.product_id, i.sku_id, i.quantity, i.role,
                               i.product_payload::text AS product_payload
                          FROM cart_item i
                          JOIN cart_entry e ON e.entry_id = i.entry_id
                         WHERE i.entry_id = :entryId AND e.deleted_at IS NULL AND i.deleted_at IS NULL
                         ORDER BY i.cart_item_id
                        """)
                .param("entryId", entryId)
                .query((rs, i) -> new ItemRow(rs.getString("cart_item_id"), rs.getString("entry_id"),
                        rs.getString("entry_kind"), rs.getString("product_id"), rs.getString("sku_id"),
                        rs.getInt("quantity"), rs.getString("role"), rs.getString("product_payload")))
                .list();
    }

    /** 상품 줄 수 (일반 + 조합 안). ORD-007 totalCount용. 배지 수는 countEntries. */
    public int countLines(String cartId) {
        return jdbc.sql("""
                        SELECT count(*) FROM cart_item i
                          JOIN cart_entry e ON e.entry_id = i.entry_id
                         WHERE e.cart_id = :cartId AND e.deleted_at IS NULL AND i.deleted_at IS NULL
                        """)
                .param("cartId", cartId)
                .query(Integer.class)
                .single();
    }

    /**
     * 장바구니 배지 수 (팀 명세 ORD-005, ORD-I01 currentCount): 일반 상품 행과 조합 묶음을 각각 1개로 센다.
     * 품절 행 포함, 수량과 구성품은 더하지 않는다. 상품 줄이 없는 묶음은 화면에 안 보이므로 세지 않는다.
     */
    public int countEntries(String cartId) {
        return jdbc.sql("""
                        SELECT count(*) FROM cart_entry e
                         WHERE e.cart_id = :cartId AND e.deleted_at IS NULL
                           AND EXISTS (SELECT 1 FROM cart_item i WHERE i.entry_id = e.entry_id AND i.deleted_at IS NULL)
                        """)
                .param("cartId", cartId)
                .query(Integer.class)
                .single();
    }

    // ------------------------------------------------------------------ 소유권

    public Optional<ItemOwner> findItemOwner(String cartItemId) {
        return jdbc.sql("""
                        SELECT i.cart_item_id, i.entry_id, e.cart_id, i.product_id, i.quantity
                          FROM cart_item i
                          JOIN cart_entry e ON e.entry_id = i.entry_id
                         WHERE i.cart_item_id = :id AND e.deleted_at IS NULL AND i.deleted_at IS NULL
                        """)
                .param("id", cartItemId)
                .query((rs, i) -> new ItemOwner(rs.getString("cart_item_id"), rs.getString("entry_id"),
                        rs.getString("cart_id"), rs.getString("product_id"), rs.getInt("quantity")))
                .optional();
    }

    public List<EntryOwner> findEntryOwners(Collection<String> entryIds) {
        if (entryIds.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("SELECT entry_id, cart_id, entry_kind FROM cart_entry WHERE entry_id IN (:ids) AND deleted_at IS NULL")
                .param("ids", entryIds)
                .query((rs, i) -> new EntryOwner(rs.getString("entry_id"), rs.getString("cart_id"),
                        rs.getString("entry_kind")))
                .list();
    }

    // ------------------------------------------------------------------ 삭제 (ORD-008·009·010, 결제 후 정리)
    // 팀 명세: DB 행은 지우지 않고 삭제 상태(deleted_at)로 바꾼다. 이미 삭제 상태인 행은 다시 세지 않는다.

    public int deleteItem(String cartItemId) {
        return jdbc.sql("UPDATE cart_item SET deleted_at = now() WHERE cart_item_id = :id AND deleted_at IS NULL")
                .param("id", cartItemId)
                .update();
    }

    /** entry에 남은(삭제 상태가 아닌) 줄이 없으면 entry도 삭제 상태로. 바꿨으면 1. */
    public int deleteEntryIfEmpty(String entryId) {
        return jdbc.sql("""
                        UPDATE cart_entry e SET deleted_at = now()
                         WHERE e.entry_id = :entryId AND e.deleted_at IS NULL
                           AND NOT EXISTS (SELECT 1 FROM cart_item i WHERE i.entry_id = e.entry_id AND i.deleted_at IS NULL)
                        """)
                .param("entryId", entryId)
                .update();
    }

    /** 묶음의 상품 줄을 삭제 상태로. 바꾼 상품 줄 수를 돌려준다. */
    public int deleteItemsOfEntries(Collection<String> entryIds) {
        if (entryIds.isEmpty()) {
            return 0;
        }
        return jdbc.sql("UPDATE cart_item SET deleted_at = now() WHERE entry_id IN (:ids) AND deleted_at IS NULL")
                .param("ids", entryIds)
                .update();
    }

    public int deleteEntries(Collection<String> entryIds) {
        if (entryIds.isEmpty()) {
            return 0;
        }
        return jdbc.sql("UPDATE cart_entry SET deleted_at = now() WHERE entry_id IN (:ids) AND deleted_at IS NULL")
                .param("ids", entryIds)
                .update();
    }
}

package com.yorijori.order.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * saved_combination, saved_combination_item.
 * 읽는 곳: ORD-002(SAVED_COMBINATION 담기), ORD-011(결제 그룹 정보), 내 조합 ORD-023(목록).
 * is_saved = true → 저장한 조합(SAVED), false → 임시 저장(DRAFT).
 */
@Repository
public class SavedCombinationRepository {

    public record SavedHead(String savedCombinationId, String userId, String sourceCombinationId, String title,
                            String imageUrl, boolean saved) {}

    /** 결제 때 주문 그룹·구매 조합에 옮길 값 (인원·상황은 NOT NULL). */
    public record GroupInfo(String title, Integer servings, String situationKey, String imageUrl) {}

    public record SavedItem(String productId, String skuId, String role, int quantity) {}

    private final JdbcClient jdbc;

    public SavedCombinationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<SavedHead> findHead(String savedCombinationId) {
        return jdbc.sql("""
                        SELECT saved_combination_id, user_id, source_combination_id, title, image_url, is_saved
                          FROM saved_combination
                         WHERE saved_combination_id = :id AND deleted_at IS NULL
                        """)
                .param("id", savedCombinationId)
                .query((rs, i) -> new SavedHead(rs.getString("saved_combination_id"), rs.getString("user_id"),
                        rs.getString("source_combination_id"), rs.getString("title"), rs.getString("image_url"),
                        rs.getBoolean("is_saved")))
                .optional();
    }

    /** 구성 줄. 메인 먼저, 같은 역할 안에서는 item_id(만든 순서) 순. */
    public List<SavedItem> findItems(String savedCombinationId) {
        return jdbc.sql("""
                        SELECT product_id, sku_id, role, quantity
                          FROM saved_combination_item
                         WHERE saved_combination_id = :id
                         ORDER BY CASE role WHEN 'MAIN' THEN 0 ELSE 1 END, item_id
                        """)
                .param("id", savedCombinationId)
                .query((rs, i) -> new SavedItem(rs.getString("product_id"), rs.getString("sku_id"),
                        rs.getString("role"), rs.getInt("quantity")))
                .list();
    }

    public Optional<GroupInfo> findGroupInfo(String savedCombinationId) {
        return jdbc.sql("""
                        SELECT title, servings, situation_key, image_url FROM saved_combination
                         WHERE saved_combination_id = :id
                        """)
                .param("id", savedCombinationId)
                .query((rs, i) -> new GroupInfo(rs.getString("title"), (Integer) rs.getObject("servings"),
                        rs.getString("situation_key"), rs.getString("image_url")))
                .optional();
    }

    // ------------------------------------------------------------------ 내 조합 목록 (ORD-023)

    /** 목록 한 줄. at = SAVED면 saved_at, DRAFT면 updated_at (정렬·cursor 기준). */
    public record ListRow(String savedCombinationId, String sourceCombinationId, String title, String imageUrl,
                          OffsetDateTime savedAt, OffsetDateTime updatedAt, OffsetDateTime at) {}

    public record ItemRow(String savedCombinationId, String productId, int quantity, String payload) {}

    /** 삭제 상태(deleted_at)는 빼고, DRAFT는 보관 기간(7일)이 지난 것도 뺀다 (FN-CMB-049). */
    private static final String TAB_FILTER = """
            user_id = :userId AND is_saved = :saved AND deleted_at IS NULL
            AND (:saved OR saved_at >= :draftSince)
            """;

    public int countTab(String userId, boolean saved, OffsetDateTime draftSince) {
        return jdbc.sql("SELECT count(*) FROM saved_combination WHERE " + TAB_FILTER)
                .param("userId", userId).param("saved", saved).param("draftSince", draftSince)
                .query(Integer.class).single();
    }

    /**
     * 최근 것부터 limit개. 정렬 = (기준 시각 DESC, saved_combination_id DESC).
     * cursor(이전 페이지 마지막 행)가 있으면 그 뒤부터 — 같은 시각이어도 빠지거나 겹치지 않는다.
     */
    public List<ListRow> findTab(String userId, boolean saved, OffsetDateTime draftSince,
                                 OffsetDateTime afterAt, String afterId, int limit) {
        String at = saved ? "saved_at" : "updated_at";
        String sql = "SELECT saved_combination_id, source_combination_id, title, image_url, saved_at, updated_at, "
                + at + " AS at FROM saved_combination WHERE " + TAB_FILTER
                + (afterAt == null ? "" : " AND (" + at + ", saved_combination_id) < (:afterAt, :afterId)")
                + " ORDER BY " + at + " DESC, saved_combination_id DESC LIMIT :limit";
        var spec = jdbc.sql(sql).param("userId", userId).param("saved", saved).param("draftSince", draftSince)
                .param("limit", limit);
        if (afterAt != null) {
            spec = spec.param("afterAt", afterAt).param("afterId", afterId);
        }
        return spec.query((rs, i) -> new ListRow(rs.getString("saved_combination_id"),
                        rs.getString("source_combination_id"), rs.getString("title"), rs.getString("image_url"),
                        rs.getObject("saved_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class),
                        rs.getObject("at", OffsetDateTime.class)))
                .list();
    }

    /** 여러 저장 조합의 구성 줄 (금액 계산용). saved_product_payload는 상품 정보를 못 받을 때의 대신 값. */
    public List<ItemRow> findItemsOf(Collection<String> savedCombinationIds) {
        if (savedCombinationIds.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("""
                        SELECT saved_combination_id, product_id, quantity, saved_product_payload::text AS payload
                          FROM saved_combination_item
                         WHERE saved_combination_id IN (:ids)
                         ORDER BY saved_combination_id, CASE role WHEN 'MAIN' THEN 0 ELSE 1 END, item_id
                        """)
                .param("ids", savedCombinationIds)
                .query((rs, i) -> new ItemRow(rs.getString("saved_combination_id"), rs.getString("product_id"),
                        rs.getInt("quantity"), rs.getString("payload")))
                .list();
    }

    /** 저장 조합과 이어진 구매 조합 1건. sharedPostId가 있으면 커뮤니티에 공유한 것. */
    public record PurchaseLink(String savedCombinationId, String purchaseCombinationId, OffsetDateTime purchasedAt,
                               String sharedPostId) {}

    /**
     * 저장 조합마다 이어진 구매 조합 (최근 결제 먼저) [가정]. 이 사용자의 PAID 주문 그룹 중
     * ① 이 저장 조합을 장바구니로 담아 결제(group_kind SAVED_COMBINATION, source = 저장 조합 ID)
     * ② 같은 AI 조합을 결제(group_kind AI_COMBINATION, source = 저장 조합의 source_combination_id)
     * ③ 결제한 조합을 C-01에서 저장해 만든 저장 조합(source_combination_id = 구매 조합 ID)
     * 김민서 C-01·M-04 문서: 저장 조합도 결제·공유 여부에 따라 공유하기 버튼과 삭제 모달 문구가 달라진다.
     */
    public List<PurchaseLink> findPurchaseLinks(String userId, Collection<String> savedCombinationIds) {
        if (savedCombinationIds.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("""
                        SELECT s.saved_combination_id, pc.purchase_combination_id, pc.purchased_at, pc.shared_post_id
                          FROM saved_combination s
                          JOIN purchased_combination pc ON pc.user_id = :userId
                          JOIN order_group g ON g.order_group_id = pc.order_group_id
                          JOIN purchase_order o ON o.order_id = g.order_id AND o.user_id = :userId AND o.status = 'PAID'
                         WHERE s.saved_combination_id IN (:ids)
                           AND ((g.group_kind = 'SAVED_COMBINATION' AND g.source_combination_id = s.saved_combination_id)
                             OR (g.group_kind = 'AI_COMBINATION' AND g.source_combination_id = s.source_combination_id)
                             OR pc.purchase_combination_id = s.source_combination_id)
                         ORDER BY s.saved_combination_id, pc.purchased_at DESC, pc.purchase_combination_id DESC
                        """)
                .param("ids", savedCombinationIds).param("userId", userId)
                .query((rs, i) -> new PurchaseLink(rs.getString("saved_combination_id"),
                        rs.getString("purchase_combination_id"), rs.getObject("purchased_at", OffsetDateTime.class),
                        rs.getString("shared_post_id")))
                .list();
    }

    // ------------------------------------------------------------------ 상세·저장 변경 (ORD-025·024·021)

    public record SavedRow(String savedCombinationId, String userId, String sourceCombinationId, String title,
                           String imageUrl, boolean saved) {}

    private static final String SAVED_COLS =
            "saved_combination_id, user_id, source_combination_id, title, image_url, is_saved";

    private static SavedRow savedRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new SavedRow(rs.getString("saved_combination_id"), rs.getString("user_id"),
                rs.getString("source_combination_id"), rs.getString("title"), rs.getString("image_url"),
                rs.getBoolean("is_saved"));
    }

    /** 바꾸기 전에 행을 잠근다 (같은 조합을 동시에 저장·해제하는 요청이 겹치지 않게). */
    public List<SavedRow> lockMany(Collection<String> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("SELECT " + SAVED_COLS + " FROM saved_combination WHERE saved_combination_id IN (:ids) AND deleted_at IS NULL "
                        + "ORDER BY saved_combination_id FOR UPDATE")
                .param("ids", ids).query((rs, i) -> savedRow(rs)).list();
    }

    /** 삭제(ORD-021 saved=false, ORD-024)용: 이미 삭제된 행도 잠근다. 같은 삭제를 다시 보내도 404가 아니라 같은 결과를 주려고. */
    public List<SavedRow> lockManyIncludingDeleted(Collection<String> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("SELECT " + SAVED_COLS + " FROM saved_combination WHERE saved_combination_id IN (:ids) "
                        + "ORDER BY saved_combination_id FOR UPDATE")
                .param("ids", ids).query((rs, i) -> savedRow(rs)).list();
    }

    /**
     * 나만의 조합에서 삭제한다 (C-01 조합 삭제, M-04 선택 삭제). 임시 저장으로 돌리지 않고 어느 탭에도 안 보이게 한다.
     * 행은 지우지 않는다: 늦게 온 EVT-005 DRAFT가 같은 조합을 새 임시 저장으로 다시 만들지 않게 하려고
     * (CombinationSavedHandler가 삭제 상태 행도 찾아 숨긴 채 구성만 갱신). 구매 기록·커뮤니티 글은 그대로.
     * 이미 삭제된 행은 그대로 두고, 실제로 삭제한 행 수를 돌려준다.
     */
    public int markDeleted(Collection<String> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        return jdbc.sql("""
                        UPDATE saved_combination
                           SET is_saved = false,
                               deleted_at = CURRENT_TIMESTAMP,
                               updated_at = CURRENT_TIMESTAMP
                         WHERE saved_combination_id IN (:ids) AND deleted_at IS NULL
                        """)
                .param("ids", ids).update();
    }

    public Optional<SavedRow> find(String id) {
        return jdbc.sql("SELECT " + SAVED_COLS + " FROM saved_combination WHERE saved_combination_id = :id AND deleted_at IS NULL")
                .param("id", id).query((rs, i) -> savedRow(rs)).optional();
    }

    /** 이 사용자의 저장 조합 중 source_combination_id가 같은 것 (가장 최근 수정). 삭제 상태는 뺀다. */
    public Optional<SavedRow> findBySource(String userId, String sourceCombinationId) {
        return findBySource(userId, sourceCombinationId, false);
    }

    /**
     * EVT-005용: 삭제 상태(7일 만료)인 임시 저장도 찾는다. 사라진 임시 저장이 새 DRAFT로 다시 생기지 않게
     * (7일은 처음 만든 때부터, 팀 명세 ORD-023) 같은 행을 갱신하기 위해서다. 살아 있는 행을 먼저 고른다.
     */
    public Optional<SavedRow> findBySourceIncludingDeleted(String userId, String sourceCombinationId) {
        return findBySource(userId, sourceCombinationId, true);
    }

    private Optional<SavedRow> findBySource(String userId, String sourceCombinationId, boolean includeDeleted) {
        return jdbc.sql("SELECT " + SAVED_COLS + " FROM saved_combination "
                        + "WHERE user_id = :userId AND source_combination_id = :source "
                        + (includeDeleted ? "" : "AND deleted_at IS NULL ")
                        + "ORDER BY (deleted_at IS NULL) DESC, updated_at DESC, saved_combination_id DESC LIMIT 1")
                .param("userId", userId).param("source", sourceCombinationId)
                .query((rs, i) -> savedRow(rs)).optional();
    }

    /**
     * 저장 여부를 바꾼다. 실제로 바뀐 행만 updated_at·saved_at을 지금으로. 바뀐 행 수를 돌려준다.
     * saved_at = 지금 상태가 시작된 시각 [가정]: SAVED면 저장한 시각(저장한 조합 탭 정렬),
     * DRAFT면 임시 저장이 시작된 시각(만료 = saved_at + 7일, 수정해도 안 바뀜 — 팀 명세 ORD-023 비고).
     * 저장하면 삭제 상태였던 임시 저장도 되살린다 (EVT-005 SAVE).
     */
    public int setSaved(Collection<String> ids, boolean saved) {
        if (ids.isEmpty()) {
            return 0;
        }
        return jdbc.sql("""
                        UPDATE saved_combination
                           SET is_saved = :saved,
                               deleted_at = CASE WHEN :saved THEN NULL ELSE deleted_at END,
                               updated_at = CURRENT_TIMESTAMP,
                               saved_at = CURRENT_TIMESTAMP
                         WHERE saved_combination_id IN (:ids) AND is_saved <> :saved
                        """)
                .param("ids", ids).param("saved", saved).update();
    }

    /**
     * 상황 값이 없는 조합의 situation_key (NOT NULL 컬럼이라 넣는 값). 결제·피드에서 온 조합을 저장할 때 쓴다.
     * 저장 개수는 상황과 관계없다: 같은 상황이라도 다른 조합은 모두 저장된다 (12/24 팀 결정, C안).
     */
    public static final String NO_SITUATION = "GENERAL";

    public void insertHead(String id, String userId, String sourceCombinationId, String situationKey, String title,
                           String mode, Integer servings, String imageUrl, boolean saved) {
        jdbc.sql("""
                        INSERT INTO saved_combination
                               (saved_combination_id, user_id, source_combination_id, situation_key, title, mode,
                                servings, image_url, source_version, is_saved)
                        VALUES (:id, :userId, :source, :situation, :title, :mode, :servings, :image, 0, :saved)
                        """)
                .param("id", id).param("userId", userId).param("source", sourceCombinationId)
                .param("situation", situationKey).param("title", title).param("mode", mode)
                .param("servings", servings).param("image", imageUrl).param("saved", saved).update();
    }

    public void insertItem(String itemId, String savedCombinationId, String productId, String skuId, String role,
                           int quantity, String payloadJson) {
        jdbc.sql("""
                        INSERT INTO saved_combination_item
                               (item_id, saved_combination_id, product_id, sku_id, role, quantity, saved_product_payload)
                        VALUES (:id, :sc, :productId, :skuId, :role, :quantity, CAST(:payload AS jsonb))
                        """)
                .param("id", itemId).param("sc", savedCombinationId).param("productId", productId)
                .param("skuId", skuId).param("role", role).param("quantity", quantity).param("payload", payloadJson)
                .update();
    }

    // ------------------------------------------------------------------ EVT-005 (조합 임시 저장·저장 요청)

    /**
     * 이 사용자의 저장 조합을 바꾸는 작업을 한 줄로 세운다 (트랜잭션이 끝나면 풀림). 행 잠금보다 먼저 잡는다.
     * DDL에 (user_id, source_combination_id) 유니크가 없어, 같은 조합이 동시에 들어오면 행이 2개 생길 수 있기 때문.
     */
    public void lockUser(String userId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('saved_combination:' || :userId, 0))")
                .param("userId", userId).query((rs, i) -> 1).single();
    }

    /**
     * 저장 여부(저장·삭제)를 마지막으로 반영한 시각 (#258 EVT-005 순서 기준). 저장 여부를 바꾼 적 없으면 비어 있다.
     * 이보다 오래된 EVT-005 SAVE·UNSAVE는 저장 여부를 바꾸지 않는다.
     */
    public Optional<OffsetDateTime> savedStateAt(String savedCombinationId) {
        return jdbc.sql("SELECT saved_state_at FROM saved_combination WHERE saved_combination_id = :id")
                .param("id", savedCombinationId)
                .query((rs, i) -> Optional.ofNullable(rs.getObject("saved_state_at", OffsetDateTime.class)))
                .optional().flatMap(o -> o);
    }

    /**
     * 저장 여부를 바꾼 시각을 남긴다. 이미 더 늦은 시각이 있으면 그대로 둔다 (값이 뒤로 가지 않음).
     * EVT-005는 이벤트의 occurredAt, ORD-021·024는 처리한 시각을 넣는다.
     */
    public void recordSavedState(Collection<String> ids, OffsetDateTime at) {
        if (ids.isEmpty()) {
            return;
        }
        jdbc.sql("""
                        UPDATE saved_combination
                           SET saved_state_at = GREATEST(COALESCE(saved_state_at, :at), :at)
                         WHERE saved_combination_id IN (:ids)
                        """)
                .param("ids", ids).param("at", at).update();
    }

    public long sourceVersion(String savedCombinationId) {
        return jdbc.sql("SELECT source_version FROM saved_combination WHERE saved_combination_id = :id")
                .param("id", savedCombinationId).query(Long.class).single();
    }

    /** saved_at = 임시 저장이 시작된 시각 또는 저장한 시각. */
    public void insertFromEvent(String id, String userId, String sourceCombinationId, String situationKey, String title,
                                String mode, int servings, String imageUrl, long version, boolean saved,
                                OffsetDateTime savedAt) {
        jdbc.sql("""
                        INSERT INTO saved_combination
                               (saved_combination_id, user_id, source_combination_id, situation_key, title, mode,
                                servings, image_url, source_version, is_saved, saved_at)
                        VALUES (:id, :userId, :source, :situation, :title, :mode, :servings, :image, :version, :saved,
                                :savedAt)
                        """)
                .param("id", id).param("userId", userId).param("source", sourceCombinationId)
                .param("situation", situationKey).param("title", title).param("mode", mode)
                .param("servings", servings).param("image", imageUrl).param("version", version)
                .param("saved", saved).param("savedAt", savedAt).update();
    }

    /** 더 새로운 version의 구성으로 바꾼다. saved_at은 그대로 (수정해도 만료 시각은 안 바뀐다). 구성 줄은 비운다. */
    public void replaceComposition(String id, String situationKey, String title, String mode, int servings,
                                   String imageUrl, long version) {
        jdbc.sql("""
                        UPDATE saved_combination
                           SET situation_key = :situation, title = :title, mode = :mode, servings = :servings,
                               image_url = :image, source_version = :version, updated_at = CURRENT_TIMESTAMP
                         WHERE saved_combination_id = :id
                        """)
                .param("id", id).param("situation", situationKey).param("title", title).param("mode", mode)
                .param("servings", servings).param("image", imageUrl).param("version", version).update();
        jdbc.sql("DELETE FROM saved_combination_item WHERE saved_combination_id = :id").param("id", id).update();
    }

    /** 이 사용자의 (삭제 상태가 아닌) 임시 저장 중 7일이 지난 것의 ID. 개수 제한은 없다 (팀 결정). */
    public List<String> findExpiredDrafts(String userId, OffsetDateTime draftSince) {
        return jdbc.sql("""
                        SELECT saved_combination_id
                          FROM saved_combination
                         WHERE user_id = :userId AND NOT is_saved AND deleted_at IS NULL
                           AND saved_at < :draftSince
                        """)
                .param("userId", userId).param("draftSince", draftSince)
                .query(String.class).list();
    }

    /** 기간이 지난 임시 저장이 있는 사용자. */
    public List<String> findUsersWithExpiredDrafts(OffsetDateTime draftSince) {
        return jdbc.sql("""
                        SELECT DISTINCT user_id FROM saved_combination
                         WHERE NOT is_saved AND saved_at < :draftSince AND deleted_at IS NULL
                        """)
                .param("draftSince", draftSince).query(String.class).list();
    }

    /**
     * 임시 저장을 삭제 상태로 바꾼다. 팀 명세(ORD-023·EVT-005): 7일 지난 임시 조합의 행은 지우지 않는다 (개수 제한은 없음, 팀 결정).
     * 구성 줄도 그대로 둔다. lockUser를 잡은 트랜잭션 안에서만 부른다.
     */
    /**
     * 결제한 AI 조합의 임시 저장을 삭제 상태로 바꾼다 (7일 만료와 같은 처리). 저장한 조합은 그대로 둔다.
     * 임시 저장은 편집하다 화면을 벗어났을 때 이어서 하라고 두는 것이라, 결제한 조합은 주문 내역에서 본다.
     * 행은 지우지 않아 늦게 온 DRAFT로 다시 생기지 않고, SAVE가 오면 되살아나 저장된다. lockUser를 잡은 트랜잭션 안에서만 부른다.
     */
    public int markPurchasedDraftsDeleted(String userId, Collection<String> combinationIds) {
        if (combinationIds.isEmpty()) {
            return 0;
        }
        return jdbc.sql("""
                        UPDATE saved_combination
                           SET deleted_at = CURRENT_TIMESTAMP
                         WHERE user_id = :userId AND source_combination_id IN (:ids)
                           AND NOT is_saved AND deleted_at IS NULL
                        """)
                .param("userId", userId).param("ids", combinationIds).update();
    }

    /** 이 사용자가 이 AI 조합을 결제한 적 있는지 (PAID 주문의 AI_COMBINATION 그룹). */
    public boolean isPurchasedAiCombination(String userId, String combinationId) {
        return jdbc.sql("""
                        SELECT EXISTS (
                            SELECT 1
                              FROM order_group g
                              JOIN purchase_order o ON o.order_id = g.order_id
                             WHERE o.user_id = :userId AND o.status = 'PAID'
                               AND g.group_kind = 'AI_COMBINATION' AND g.source_combination_id = :combinationId)
                        """)
                .param("userId", userId).param("combinationId", combinationId)
                .query(Boolean.class).single();
    }

    public int markDraftsDeleted(Collection<String> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        return jdbc.sql("""
                        UPDATE saved_combination
                           SET deleted_at = CURRENT_TIMESTAMP
                         WHERE saved_combination_id IN (:ids) AND NOT is_saved AND deleted_at IS NULL
                        """)
                .param("ids", ids).update();
    }
}

package com.yorijori.community.repository;

import com.yorijori.community.dto.FeedComposition;
import com.yorijori.community.dto.FeedCursor;
import com.yorijori.community.dto.FeedDetail;
import com.yorijori.community.dto.FeedSearch;
import com.yorijori.community.dto.FeedSort;
import com.yorijori.community.dto.FeedSummary;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class PostRepository {

    // 상품 복사본(s)이 없거나 삭제됐거나 판매가 또는 품절 여부를 모르면(NULL) 품절로 본다
    private static final String SOLD_OUT =
            "COALESCE(s.deleted_at IS NOT NULL OR s.price_krw IS NULL OR s.is_sold_out, TRUE)";

    // 품절을 뺀 판매가 × 수량 합계. 목록의 금액과 금액대 필터가 같은 식을 쓴다
    private static final String TOTAL_AMOUNT = "COALESCE(SUM(CAST(s.price_krw AS BIGINT) * pp.quantity), 0)";

    // 피드마다 따로 계산하면 전체 개수를 셀 때 느려서 한 번에 묶어 계산한다. 살 수 있는 상품이 없는 피드는 0원이다
    private static final String PRICE_MATCHES = """
            p.post_id IN (SELECT priced.post_id
                            FROM post priced LEFT JOIN post_product pp ON pp.post_id = priced.post_id
                                 LEFT JOIN product_snapshot s ON s.product_id = pp.product_id AND NOT %s
                           GROUP BY priced.post_id
                          HAVING %s BETWEEN :minAmount AND :maxAmount)""".formatted(SOLD_OUT, TOTAL_AMOUNT);

    // 검색 식은 V4의 색인 식과 같아야 색인을 쓴다. 표마다 따로 찾아 합쳐야(UNION) 다섯 색인을 모두 쓴다
    private static final String KEYWORD_MATCHES = """
            p.post_id IN (
                SELECT post_id FROM post WHERE lower(normalize(title, NFKC)) LIKE :keyword
                UNION SELECT post_id FROM post WHERE lower(normalize(introduction, NFKC)) LIKE :keyword
                UNION SELECT post_id FROM post_product WHERE lower(normalize(product_name_snapshot, NFKC)) LIKE :keyword
                UNION SELECT pt.post_id FROM post_hashtag pt JOIN hashtag h ON h.hashtag_id = pt.hashtag_id
                       WHERE h.normalized_name LIKE :keyword
                UNION SELECT pp.post_id FROM post_product pp JOIN product_snapshot s ON s.product_id = pp.product_id
                       WHERE lower(normalize(s.brand, NFKC)) LIKE :keyword)""";
    private static final String HASHTAG_MATCHES = """
            p.post_id IN (SELECT pt.post_id FROM post_hashtag pt JOIN hashtag h ON h.hashtag_id = pt.hashtag_id
                           WHERE h.normalized_name = :hashtag)""";
    // 와일드카드가 없는 LIKE는 전체 일치이고, =와 달리 pg_bigm 색인을 쓴다
    private static final String BRAND_MATCHES = """
            p.post_id IN (SELECT pp.post_id FROM post_product pp JOIN product_snapshot s ON s.product_id = pp.product_id
                           WHERE lower(normalize(s.brand, NFKC)) LIKE :brand)""";

    private final JdbcClient jdbc;

    public PostRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 목록 항목과, 다음 묶음을 이어서 조회할 위치. */
    public record FeedRow(FeedSummary feed, FeedCursor cursor) {
    }

    /** 조건에 맞는 게시 상태의 피드를 after 다음부터 limit개 조회한다. after가 null이면 처음부터다. */
    public List<FeedRow> findPublishedPage(FeedSearch search, FeedSort sort, FeedCursor after, int limit) {
        // 정렬 순서는 ix_post__popular, ix_post__feed 인덱스와 같다
        String keys = switch (sort) {
            case POPULAR -> "p.like_count, p.published_at, p.post_id";
            case LATEST -> "p.published_at, p.post_id";
        };
        String afterKeys = switch (sort) {
            case POPULAR -> ":likeCount, :publishedAt, :feedId";
            case LATEST -> ":publishedAt, :feedId";
        };
        Where where = where(search);
        if (after != null) {
            where.and("(" + keys + ") < (" + afterKeys + ")", Map.of(
                    "likeCount", after.likeCount(),
                    "publishedAt", after.publishedAt().atOffset(ZoneOffset.UTC),
                    "feedId", after.feedId()));
        }
        JdbcClient.StatementSpec query = jdbc.sql("""
                        SELECT p.post_id, p.title, p.author_nickname_snapshot, p.like_count, p.published_at,
                               (SELECT ph.image_url FROM post_photo ph
                                 WHERE ph.post_id = p.post_id ORDER BY ph.position LIMIT 1) AS image_url,
                               ARRAY(SELECT h.name
                                       FROM post_hashtag pt JOIN hashtag h ON h.hashtag_id = pt.hashtag_id
                                      WHERE pt.post_id = p.post_id ORDER BY pt.position) AS hashtags,
                               (SELECT COUNT(*) FROM post_product pp WHERE pp.post_id = p.post_id) AS item_count,
                               (SELECT %s
                                  FROM post_product pp JOIN product_snapshot s ON s.product_id = pp.product_id
                                 WHERE pp.post_id = p.post_id AND NOT %s) AS total_amount
                          FROM post p
                         WHERE %s
                         ORDER BY %s DESC
                         LIMIT :limit
                        """.formatted(TOTAL_AMOUNT, SOLD_OUT, where.sql(), keys.replace(",", " DESC,")))
                .params(where.params())
                .param("limit", limit);
        return query.query((rs, rowNum) -> {
            FeedSummary feed = new FeedSummary(
                    rs.getString("post_id"),
                    rs.getString("image_url"),
                    rs.getString("title"),
                    rs.getInt("item_count"),
                    rs.getLong("total_amount"),
                    List.of((String[]) rs.getArray("hashtags").getArray()),
                    rs.getString("author_nickname_snapshot"),
                    rs.getInt("like_count"));
            return new FeedRow(feed, new FeedCursor(sort, feed.likeCount(),
                    rs.getObject("published_at", OffsetDateTime.class).toInstant(), feed.feedId()));
        }).list();
    }

    /** 조건에 맞는 게시 상태의 피드 수. */
    public long countPublished(FeedSearch search) {
        Where where = where(search);
        return jdbc.sql("SELECT COUNT(*) FROM post p WHERE " + where.sql())
                .params(where.params())
                .query(Long.class).single();
    }

    /** 검색된 피드에 많이 붙은 해시태그. 검색한 태그 자신은 뺀다. 개수가 같으면 가나다순이다. */
    public List<String> findRelatedHashtags(FeedSearch search, int limit) {
        Where where = where(search);
        return jdbc.sql("""
                        SELECT h.name
                          FROM post p JOIN post_hashtag pt ON pt.post_id = p.post_id
                               JOIN hashtag h ON h.hashtag_id = pt.hashtag_id
                         WHERE %s AND h.normalized_name NOT IN (:searched)
                         GROUP BY h.hashtag_id
                         ORDER BY COUNT(*) DESC, h.normalized_name COLLATE "C"
                         LIMIT :limit
                        """.formatted(where.sql()))
                .params(where.params())
                .param("searched", List.of(
                        search.keyword() == null ? "" : search.keyword(),
                        search.hashtag() == null ? "" : search.hashtag()))
                .param("limit", limit)
                .query(String.class).list();
    }

    /** 없거나 게시 상태가 아니면 비어 있다. 좋아요·저장 여부는 userId 기준이다. */
    @Transactional(readOnly = true)
    public Optional<FeedDetail> findPublished(String feedId, String userId) {
        return findPost(feedId, userId)
                .map(post -> new FeedDetail(post, findImageUrls(feedId), findHashtags(feedId), findItems(feedId)));
    }

    /** 게시할 때 저장한 조합 구성. 없거나 게시 상태가 아니면 비어 있다. 품절은 받는 쪽이 확인하므로 거르지 않는다. */
    @Transactional(readOnly = true)
    public Optional<FeedComposition> findPublishedComposition(String feedId) {
        return jdbc.sql("""
                        SELECT p.post_id, p.title, p.author_nickname_snapshot, p.servings,
                               (SELECT ph.image_url FROM post_photo ph
                                 WHERE ph.post_id = p.post_id ORDER BY ph.position LIMIT 1) AS image_url
                          FROM post p
                         WHERE p.post_id = :feedId AND p.status = 'PUBLISHED'
                        """)
                .param("feedId", feedId)
                .query((rs, rowNum) -> new FeedComposition(
                        rs.getString("post_id"),
                        rs.getString("title"),
                        rs.getString("image_url"),
                        rs.getString("author_nickname_snapshot"),
                        rs.getObject("servings", Integer.class),
                        findCompositionItems(feedId)))
                .optional();
    }

    /** 게시 상태인 글의 작성자. 없거나 게시 상태가 아니면 비어 있다. */
    public Optional<String> findPublishedAuthor(String feedId) {
        return jdbc.sql("SELECT author_user_id FROM post WHERE post_id = :feedId AND status = 'PUBLISHED'")
                .param("feedId", feedId)
                .query(String.class)
                .optional();
    }

    /** 작성자가 쓴 모든 글의 닉네임을 바꾸고 바뀐 글 수를 돌려준다. */
    public int updateAuthorNickname(String authorUserId, String nickname) {
        return jdbc.sql("""
                        UPDATE post
                           SET author_nickname_snapshot = :nickname, updated_at = CURRENT_TIMESTAMP
                         WHERE author_user_id = :authorUserId
                        """)
                .param("nickname", nickname)
                .param("authorUserId", authorUserId)
                .update();
    }

    private static Where where(FeedSearch search) {
        Where where = new Where();
        where.and("p.status = 'PUBLISHED'", Map.of());
        if (search.keyword() != null) {
            where.and(KEYWORD_MATCHES, Map.of("keyword", "%" + escapeLike(search.keyword()) + "%"));
        }
        if (search.hashtag() != null) {
            where.and(HASHTAG_MATCHES, Map.of("hashtag", search.hashtag()));
        }
        if (search.brand() != null) {
            where.and(BRAND_MATCHES, Map.of("brand", escapeLike(search.brand())));
        }
        if (search.situation() != null) {
            where.and("p.situation_code = :situation", Map.of("situation", search.situation().name()));
        }
        if (search.headcount() != null) {
            where.and("p.servings BETWEEN :minServings AND :maxServings", Map.of(
                    "minServings", search.headcount().min(), "maxServings", search.headcount().max()));
        }
        if (search.priceRange() != null) {
            where.and(PRICE_MATCHES, Map.of(
                    "minAmount", search.priceRange().min(), "maxAmount", search.priceRange().max()));
        }
        return where;
    }

    /** %와 _를 글자 그대로 찾는다. */
    private static String escapeLike(String text) {
        return text.replaceAll("[\\\\%_]", "\\\\$0");
    }

    /** AND로 잇는 조건과 그 값. */
    private record Where(List<String> conditions, Map<String, Object> params) {

        Where() {
            this(new ArrayList<>(), new HashMap<>());
        }

        void and(String condition, Map<String, ?> values) {
            conditions.add(condition);
            params.putAll(values);
        }

        String sql() {
            return String.join(" AND ", conditions);
        }
    }

    private Optional<FeedDetail.Post> findPost(String feedId, String userId) {
        return jdbc.sql("""
                        SELECT p.*,
                               EXISTS (SELECT 1 FROM post_like l
                                        WHERE l.post_id = p.post_id AND l.user_id = :userId) AS liked,
                               EXISTS (SELECT 1 FROM post_bookmark b
                                        WHERE b.post_id = p.post_id AND b.user_id = :userId
                                          AND b.deleted_at IS NULL) AS bookmarked
                          FROM post p
                         WHERE p.post_id = :feedId AND p.status = 'PUBLISHED'
                        """)
                .param("feedId", feedId)
                .param("userId", userId)
                .query((rs, rowNum) -> new FeedDetail.Post(
                        rs.getString("post_id"),
                        rs.getString("author_user_id"),
                        rs.getString("author_nickname_snapshot"),
                        rs.getString("purchase_combination_id"),
                        rs.getString("title"),
                        rs.getString("introduction"),
                        rs.getObject("published_at", OffsetDateTime.class).toInstant(),
                        rs.getString("situation_code"),
                        rs.getObject("servings", Integer.class),
                        rs.getInt("like_count"),
                        rs.getBoolean("liked"),
                        rs.getBoolean("bookmarked")))
                .optional();
    }

    private List<FeedComposition.Item> findCompositionItems(String feedId) {
        return jdbc.sql("SELECT product_id, quantity FROM post_product WHERE post_id = :feedId ORDER BY position")
                .param("feedId", feedId)
                .query((rs, rowNum) -> new FeedComposition.Item(rs.getString("product_id"), rs.getInt("quantity")))
                .list();
    }

    private List<String> findImageUrls(String feedId) {
        return jdbc.sql("SELECT image_url FROM post_photo WHERE post_id = :feedId ORDER BY position")
                .param("feedId", feedId).query(String.class).list();
    }

    private List<String> findHashtags(String feedId) {
        return jdbc.sql("""
                        SELECT h.name
                          FROM post_hashtag ph JOIN hashtag h ON h.hashtag_id = ph.hashtag_id
                         WHERE ph.post_id = :feedId
                         ORDER BY ph.position
                        """)
                .param("feedId", feedId).query(String.class).list();
    }

    /** 구성·수량·상품명은 게시할 때 저장한 값, 가격·품절은 상품 복사본의 현재 값이다. */
    private List<FeedDetail.Item> findItems(String feedId) {
        return jdbc.sql("""
                        SELECT pp.product_id, pp.product_name_snapshot, pp.quantity, s.image_url,
                               CAST(s.list_price_krw AS BIGINT) AS list_price,
                               CAST(s.price_krw AS BIGINT) AS sale_price,
                               %s AS sold_out
                          FROM post_product pp LEFT JOIN product_snapshot s ON s.product_id = pp.product_id
                         WHERE pp.post_id = :feedId
                         ORDER BY pp.position
                        """.formatted(SOLD_OUT))
                .param("feedId", feedId)
                .query((rs, rowNum) -> new FeedDetail.Item(
                        rs.getString("product_id"),
                        rs.getString("product_name_snapshot"),
                        rs.getString("image_url"),
                        rs.getInt("quantity"),
                        rs.getObject("list_price", Long.class),
                        rs.getObject("sale_price", Long.class),
                        rs.getBoolean("sold_out")))
                .list();
    }
}

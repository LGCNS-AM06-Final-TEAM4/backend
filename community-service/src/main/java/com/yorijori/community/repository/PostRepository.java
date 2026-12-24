package com.yorijori.community.repository;

import com.yorijori.community.dto.FeedComposition;
import com.yorijori.community.dto.FeedDetail;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class PostRepository {

    private final JdbcClient jdbc;

    public PostRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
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

    /**
     * 구성·수량·상품명은 게시할 때 저장한 값, 가격·품절은 상품 복사본의 현재 값이다.
     * 복사본이 없거나 삭제됐거나 판매가 또는 품절 여부를 모르면(NULL) 품절로 본다.
     */
    private List<FeedDetail.Item> findItems(String feedId) {
        return jdbc.sql("""
                        SELECT pp.product_id, pp.product_name_snapshot, pp.quantity, s.image_url,
                               CAST(s.list_price_krw AS BIGINT) AS list_price,
                               CAST(s.price_krw AS BIGINT) AS sale_price,
                               COALESCE(s.deleted_at IS NOT NULL OR s.price_krw IS NULL OR s.is_sold_out, TRUE)
                                   AS sold_out
                          FROM post_product pp LEFT JOIN product_snapshot s ON s.product_id = pp.product_id
                         WHERE pp.post_id = :feedId
                         ORDER BY pp.position
                        """)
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

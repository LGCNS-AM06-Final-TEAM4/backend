package com.yorijori.community.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 피드 저장(북마크). 해제하면 행을 지우지 않고 deleted_at을 채운다. */
@Repository
public class PostBookmarkRepository {

    private final JdbcClient jdbc;

    public PostBookmarkRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 해제했던 피드면 저장 시각을 새로 기록하며 되살린다. 이미 저장한 피드면 그대로 둔다. */
    public void save(String userId, String postId) {
        jdbc.sql("""
                        INSERT INTO post_bookmark (user_id, post_id)
                        VALUES (:userId, :postId)
                        ON CONFLICT (user_id, post_id) DO UPDATE
                           SET deleted_at = NULL, created_at = CURRENT_TIMESTAMP
                         WHERE post_bookmark.deleted_at IS NOT NULL
                        """)
                .param("userId", userId)
                .param("postId", postId)
                .update();
    }

    public void cancel(String userId, String postId) {
        jdbc.sql("""
                        UPDATE post_bookmark
                           SET deleted_at = CURRENT_TIMESTAMP
                         WHERE user_id = :userId AND post_id = :postId AND deleted_at IS NULL
                        """)
                .param("userId", userId)
                .param("postId", postId)
                .update();
    }
}

package com.yorijori.community;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Flyway 마이그레이션(V1~)을 실제 PostgreSQL 18에 적용하고 제약 조건이 동작하는지 확인한다.
 * H2 테스트(CommunityServiceApplicationTests)는 부분 인덱스·btrim 등을 지원하지 않아 V2를 검증할 수 없다.
 * Docker가 없으면 이 클래스만 건너뛴다(빌드는 실패하지 않음). 각 테스트는 트랜잭션 롤백으로 서로 영향을 주지 않는다.
 */
@SpringBootTest
@ActiveProfiles("pgtest")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
@Transactional
class CommunitySchemaPostgresTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            // 운영 설정(application.yml)의 datasource URL과 같이 community 스키마를 기본 경로로 둔다
            .withUrlParam("currentSchema", "community");

    @Autowired
    private Flyway flyway;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void migrationsAreAppliedInOrder() {
        // Flyway가 스키마를 만들 때 남기는 기록(버전 없음)은 제외하고 버전 마이그레이션만 본다
        List<String> versions = java.util.Arrays.stream(flyway.info().applied())
                .map(MigrationInfo::getVersion)
                .filter(java.util.Objects::nonNull)
                .map(Object::toString)
                .toList();
        assertThat(versions).containsExactly("1", "2");
    }

    @Test
    void allCommunityTablesExist() {
        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables "
                        + "WHERE table_schema = 'community' AND table_type = 'BASE TABLE' "
                        + "AND table_name <> 'flyway_schema_history' ORDER BY table_name",
                String.class);
        assertThat(tables).containsExactlyInAnyOrder(
                "post", "post_product", "post_photo", "hashtag", "post_hashtag",
                "post_like", "post_bookmark", "recent_search", "product_snapshot",
                "inbox_event", "outbox_event");
    }

    @Test
    void samePurchaseCombinationCannotBePostedTwice() {
        insertPost("p1", "comb-1", "order-1", "제목");
        insertPost("p2", "comb-2", "order-1", "같은 주문의 다른 조합");

        assertThatThrownBy(() -> insertPost("p3", "comb-1", "order-1", "중복"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_post__purchase_combination");
    }

    @Test
    void blankTitleIsRejected() {
        assertThatThrownBy(() -> insertPost("p1", "comb-1", "order-1", "   "))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_post__title_not_blank");
    }

    @Test
    void titleLongerThan30IsRejected() {
        assertThatThrownBy(() -> insertPost("p1", "comb-1", "order-1", "가".repeat(31)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void nonPositiveServingsIsRejected() {
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO post (post_id, author_user_id, author_nickname_snapshot, purchase_combination_id, "
                        + "purchase_order_id, purchase_verified_at, title, situation_code, servings) "
                        + "VALUES ('p1', 'u1', '닉네임', 'comb-1', 'order-1', now(), '제목', 'PARTY', 0)"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_post__servings_positive");
    }

    @Test
    void nonPositiveQuantityIsRejected() {
        insertPost("p1", "comb-1", "order-1", "제목");

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO post_product (post_id, position, product_id, quantity, product_name_snapshot) "
                        + "VALUES ('p1', 1, 'prod-1', 0, '상품')"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_post_product__quantity_positive");
    }

    @Test
    void duplicateNormalizedHashtagIsRejected() {
        jdbc.update("INSERT INTO hashtag (hashtag_id, name, normalized_name) VALUES ('h1', '캠핑', '캠핑')");

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO hashtag (hashtag_id, name, normalized_name) VALUES ('h2', '#캠핑', '캠핑')"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_hashtag__normalized_name");
    }

    @Test
    void duplicatePhotoPositionIsRejected() {
        insertPost("p1", "comb-1", "order-1", "제목");
        jdbc.update("INSERT INTO post_photo (photo_id, post_id, position, image_url) VALUES ('ph1', 'p1', 1, 'a')");

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO post_photo (photo_id, post_id, position, image_url) VALUES ('ph2', 'p1', 1, 'b')"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_post_photo__post_position");
    }

    @Test
    void deletingPostCascadesToChildrenButKeepsHashtag() {
        insertPost("p1", "comb-1", "order-1", "제목");
        jdbc.update("INSERT INTO post_product (post_id, position, product_id, quantity, product_name_snapshot) "
                + "VALUES ('p1', 1, 'prod-1', 2, '상품')");
        jdbc.update("INSERT INTO post_photo (photo_id, post_id, position, image_url) VALUES ('ph1', 'p1', 1, 'a')");
        jdbc.update("INSERT INTO hashtag (hashtag_id, name, normalized_name) VALUES ('h1', '캠핑', '캠핑')");
        jdbc.update("INSERT INTO post_hashtag (post_id, hashtag_id, position) VALUES ('p1', 'h1', 1)");
        jdbc.update("INSERT INTO post_like (user_id, post_id) VALUES ('u2', 'p1')");
        jdbc.update("INSERT INTO post_bookmark (user_id, post_id) VALUES ('u2', 'p1')");

        jdbc.update("DELETE FROM post WHERE post_id = 'p1'");

        for (String child : List.of("post_product", "post_photo", "post_hashtag", "post_like", "post_bookmark")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + child, Integer.class))
                    .as(child).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM hashtag", Integer.class)).isEqualTo(1);
    }

    private void insertPost(String postId, String combinationId, String orderId, String title) {
        jdbc.update(
                "INSERT INTO post (post_id, author_user_id, author_nickname_snapshot, purchase_combination_id, "
                        + "purchase_order_id, purchase_verified_at, title, situation_code) "
                        + "VALUES (?, 'u1', '닉네임', ?, ?, now(), ?, 'PARTY')",
                postId, combinationId, orderId, title);
    }
}

package com.yorijori.community;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
        assertThat(versions).containsExactly("1", "2", "3");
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
    void deletedPostStillBlocksRepostingSameCombination() {
        // 삭제는 상태로 관리하고, 삭제 상태여도 같은 구매 조합은 다시 게시할 수 없다(V2 주석의 의도)
        insertPost("p1", "comb-1", "order-1", "제목");
        jdbc.update("UPDATE post SET status = 'DELETED' WHERE post_id = 'p1'");

        assertThatThrownBy(() -> insertPost("p2", "comb-1", "order-1", "다시 게시"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_post__purchase_combination");
    }

    @ParameterizedTest
    @ValueSource(strings = {"   ", "\t\n", "\u3000\u3000"})
    void whitespaceOnlyTitleIsRejected(String title) {
        // 일반 공백뿐 아니라 탭·줄바꿈·전각 공백만 있는 제목도 막는다
        assertThatThrownBy(() -> insertPost("p1", "comb-1", "order-1", title))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_post__title_not_blank");
    }

    @Test
    void titleWithSurroundingSpacesIsAccepted() {
        insertPost("p1", "comb-1", "order-1", " 캠핑 ");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM post", Integer.class)).isEqualTo(1);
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

    @ParameterizedTest
    @ValueSource(strings = {
        "INSERT INTO post_product (post_id, position, product_id, quantity, product_name_snapshot) "
                + "VALUES ('p1', 1, 'prod-1', 2, '상품')",
        "INSERT INTO post_photo (photo_id, post_id, position, image_url) VALUES ('ph1', 'p1', 1, 'a')",
        "INSERT INTO post_hashtag (post_id, hashtag_id, position) VALUES ('p1', 'h1', 1)",
        "INSERT INTO post_like (user_id, post_id) VALUES ('u2', 'p1')",
        "INSERT INTO post_bookmark (user_id, post_id) VALUES ('u2', 'p1')"
    })
    void deletingPostWithChildRowIsRejected(String insertChild) {
        // 삭제는 상태로 관리한다. 하위 데이터가 있는 게시글을 실수로 DELETE하면 FK가 거부한다(CASCADE 없음)
        insertPost("p1", "comb-1", "order-1", "제목");
        jdbc.update("INSERT INTO hashtag (hashtag_id, name, normalized_name) VALUES ('h1', '캠핑', '캠핑')");
        jdbc.update(insertChild);

        // 거부된 뒤에는 PostgreSQL이 트랜잭션을 중단하므로 추가 조회 없이 FK 위반 메시지로 확인한다
        assertThatThrownBy(() -> jdbc.update("DELETE FROM post WHERE post_id = 'p1'"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("violates foreign key constraint")
                .hasMessageContaining("__post");
    }

    @Test
    void deletedRecentSearchIsRevivedBySearchingAgain() {
        // API-COM-010 삭제는 deleted_at 표시, 같은 검색어를 다시 검색하면 같은 행을 되살린다(PK 충돌 없음)
        jdbc.update("INSERT INTO recent_search (user_id, normalized_query, query_text) VALUES ('u1', '캠핑', '캠핑')");
        jdbc.update("UPDATE recent_search SET deleted_at = now() WHERE user_id = 'u1' AND normalized_query = '캠핑'");
        assertThat(activeRecentSearchCount("u1")).isZero();

        jdbc.update("INSERT INTO recent_search (user_id, normalized_query, query_text) VALUES ('u1', '캠핑', '캠핑 ') "
                + "ON CONFLICT (user_id, normalized_query) "
                + "DO UPDATE SET deleted_at = NULL, searched_at = now(), query_text = EXCLUDED.query_text");

        assertThat(activeRecentSearchCount("u1")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recent_search", Integer.class)).isEqualTo(1);
    }

    private int activeRecentSearchCount(String userId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM recent_search WHERE user_id = ? AND deleted_at IS NULL", Integer.class, userId);
    }

    private void insertPost(String postId, String combinationId, String orderId, String title) {
        jdbc.update(
                "INSERT INTO post (post_id, author_user_id, author_nickname_snapshot, purchase_combination_id, "
                        + "purchase_order_id, purchase_verified_at, title, situation_code) "
                        + "VALUES (?, 'u1', '닉네임', ?, ?, now(), ?, 'PARTY')",
                postId, combinationId, orderId, title);
    }
}

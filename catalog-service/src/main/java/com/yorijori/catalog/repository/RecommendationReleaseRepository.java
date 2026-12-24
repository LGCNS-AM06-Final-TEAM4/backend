package com.yorijori.catalog.repository;

import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 추천용 발행판의 저장과 조회. catalog_release에는 상품 적재 배치의 기록도 있어 버전 앞글자(PREFIX)로 구분한다. */
@Repository
@RequiredArgsConstructor
public class RecommendationReleaseRepository {
    public static final String PREFIX = "rec-";
    private final JdbcClient jdbc;
    private final JsonMapper json;

    public record Release(String version, String status, JsonNode manifest) {}

    /** 여러 서버가 동시에 발행하지 않게 한다. 트랜잭션이 끝나면 풀린다. */
    public boolean tryLock() {
        return jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtext('catalog.recommendation-publish'))")
                .query(Boolean.class).single();
    }

    public Optional<Release> current() {
        return jdbc.sql("""
                SELECT r.catalog_version, r.status, r.manifest::text FROM catalog.recommendation_publication
                  JOIN catalog.catalog_release r USING (catalog_version)
                """).query((rs, row) -> release(rs.getString(1), rs.getString(2), rs.getString(3))).optional();
    }

    public Optional<Release> find(String version) {
        return jdbc.sql("SELECT catalog_version, status, manifest::text FROM catalog.catalog_release WHERE catalog_version = :v")
                .param("v", version)
                .query((rs, row) -> release(rs.getString(1), rs.getString(2), rs.getString(3))).optional();
    }

    private Release release(String version, String status, String manifest) {
        return new Release(version, status, json.readTree(manifest));
    }

    public List<JsonNode> items(String version, String after, int limit) {
        return jdbc.sql("""
                SELECT payload::text FROM catalog.catalog_release_item
                 WHERE catalog_version = :v AND product_id COLLATE "C" > :after
                 ORDER BY product_id COLLATE "C" LIMIT :limit
                """).param("v", version).param("after", after).param("limit", limit)
                .query((rs, row) -> json.readTree(rs.getString(1))).list();
    }

    public void insert(String version, String manifest, String items) {
        jdbc.sql("""
                INSERT INTO catalog.catalog_release (catalog_version, manifest, status, published_at)
                VALUES (:v, :manifest::jsonb, 'PUBLISHED', now())
                """).param("v", version).param("manifest", manifest).update();
        jdbc.sql("""
                INSERT INTO catalog.catalog_release_item (catalog_version, product_id, payload)
                SELECT :v, item->>'productId', item FROM jsonb_array_elements(:items::jsonb) item
                """).param("v", version).param("items", items).update();
    }

    /** 이전에 발행한 내용으로 되돌아온 경우 그 발행판을 다시 현재 판으로 쓴다. */
    public void touch(String version) {
        jdbc.sql("UPDATE catalog.catalog_release SET published_at = now() WHERE catalog_version = :v")
                .param("v", version).update();
    }

    public void makeCurrent(String version) {
        jdbc.sql("""
                INSERT INTO catalog.recommendation_publication (singleton, catalog_version) VALUES (true, :v)
                ON CONFLICT (singleton) DO UPDATE SET catalog_version = EXCLUDED.catalog_version
                """).param("v", version).update();
    }

    /** 다음 발행판이 나온 지 hours시간이 지난 발행판을 지운다. 철회한 발행판은 다시 발행되지 않도록 남긴다. */
    public void deleteSuperseded(int hours) {
        String old = """
                SELECT r.catalog_version FROM catalog.catalog_release r
                 WHERE r.status = 'PUBLISHED' AND starts_with(r.catalog_version, :prefix)
                   AND r.catalog_version NOT IN (SELECT catalog_version FROM catalog.recommendation_publication)
                   AND EXISTS (SELECT 1 FROM catalog.catalog_release n
                                WHERE starts_with(n.catalog_version, :prefix) AND n.published_at > r.published_at
                                  AND n.published_at < now() - make_interval(hours => :hours))
                """;
        // 상품 행을 먼저 지우므로 대상 버전은 한 번만 정한다.
        var versions = jdbc.sql(old).param("prefix", PREFIX).param("hours", hours).query(String.class).list();
        if (versions.isEmpty()) {
            return;
        }
        jdbc.sql("DELETE FROM catalog.catalog_release_item WHERE catalog_version IN (:v)").param("v", versions).update();
        jdbc.sql("DELETE FROM catalog.catalog_release WHERE catalog_version IN (:v)").param("v", versions).update();
    }
}

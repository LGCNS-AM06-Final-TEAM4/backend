package com.yorijori.preference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "preference.home.approved-dictionary=d1", "INTERNAL_API_KEY=test-only",
        "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.datasource.password=test-only", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class SeasoningPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    private static final String SEARCH = "/api/v1/seasonings";
    private static final String MINE = "/api/v1/preferences/me/seasonings";
    private static final String BODY = """
            {"pantryItemIds":["salt"],"customNames":["  집  된장 "]}
            """;
    private static final String EMPTY = """
            {"pantryItemIds":[],"customNames":[]}
            """;
    private final String user = UUID.randomUUID().toString();
    private final String key = UUID.randomUUID().toString();

    @BeforeEach
    void dictionary() {
        // 운영 표준 목록과 섞이지 않게 이 테스트의 사전만 쓴다.
        db.update("DELETE FROM preference.pantry_item WHERE dictionary_version='pantry-v1'");
        db.update("""
                INSERT INTO preference.pantry_item(pantry_item_id,name,category,dictionary_version,active)
                VALUES ('salt','소금','BASIC','p1',true),('paste','간장','PASTE','p1',true),
                       ('inactive','소금2','BASIC','p1',false),('other','소금3','ETC','p1',true)
                ON CONFLICT DO NOTHING
                """);
    }

    private MockHttpServletRequestBuilder save(String id, int version, String body) {
        return put(MINE).header("X-User-Id", user).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", id).header("If-Match", "\"" + version + "\"").content(body);
    }

    @Test
    void searchOnlyActiveStandardsAndRequireLogin() throws Exception {
        mvc.perform(get(SEARCH)).andExpect(status().isUnauthorized());
        mvc.perform(get(MINE)).andExpect(status().isUnauthorized());
        mvc.perform(get(SEARCH).header("X-User-Id", user).param("keyword"," 소 "))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].pantryItemId").value("salt"));
        mvc.perform(get(SEARCH).header("X-User-Id", user).param("category","PASTE").param("keyword","소"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
    }

    @Test
    void replaceClearAndReplayReturnsCurrentStateAndOriginalRevision() throws Exception {
        mvc.perform(get(MINE).header("X-User-Id",user)).andExpect(header().string("ETag","\"0\""))
                .andExpect(jsonPath("$.data.totalCount").value(0));
        mvc.perform(save(key,0,BODY)).andExpect(status().isOk()).andExpect(header().string("ETag","\"1\""))
                .andExpect(jsonPath("$.data.totalCount").value(2))
                .andExpect(jsonPath("$.data.items[0].dictionaryVersion").value("p1"))
                .andExpect(jsonPath("$.data.items[1].name").value("  집  된장 "))
                .andExpect(jsonPath("$.data.items[1].entryId").isNotEmpty())
                .andExpect(jsonPath("$.data.items[1].mappingStatus").value("UNMAPPED"))
                .andExpect(jsonPath("$.data.items[1].pantryItemId").isEmpty());
        mvc.perform(get(MINE).header("X-User-Id", "other")).andExpect(jsonPath("$.data.totalCount").value(0));
        mvc.perform(save(key,0,EMPTY)).andExpect(status().is(422))
                .andExpect(jsonPath("$.error.code").value("COMMAND_PAYLOAD_MISMATCH"));
        String second = UUID.randomUUID().toString();
        mvc.perform(save(second,0,EMPTY)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));
        mvc.perform(save(second,1,BODY)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("NO_CHANGES"));
        mvc.perform(save(second,1,EMPTY)).andExpect(status().isOk());
        mvc.perform(save(key,0,BODY)).andExpect(status().isOk()).andExpect(header().string("ETag","\"2\""))
                .andExpect(header().string("Applied-Pantry-Revision","1"))
                .andExpect(jsonPath("$.data.items").isEmpty());
        assertThat(db.queryForObject("SELECT owned FROM preference.pantry_input_entry WHERE user_id=?",
                Boolean.class,user)).isFalse();
        assertThat(db.queryForObject("SELECT response_payload::text FROM preference.command_receipt WHERE user_id=? AND command_id=?",
                String.class,user,key)).doesNotContain("된장");
    }

    @Test
    void rejectsBadInputWithoutAdvancingRevision() throws Exception {
        mvc.perform(put(MINE).header("X-User-Id",user).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().is(428));
        for (String body : new String[]{"{}", BODY.replace("salt","inactive"), BODY.replace("\"salt\"","1"),
                BODY.replace("\"salt\"","null"), BODY.replace("집  된장"," ")}) {
            mvc.perform(save(key,0,body)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("INVALID_SEASONING"));
        }
        for (String body : new String[]{BODY.replace("salt","salt\",\"salt"), BODY.replace("집  된장","간장"),
                BODY.replace("집  된장","집 된장\",\"집  된장")}) {
            mvc.perform(save(key,0,body)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("DUPLICATE_SEASONING"));
        }
        mvc.perform(save(key,0,BODY)).andExpect(status().isOk());
    }

    @Test
    void keepsReviewedEntryWhenOnlySpacingChangesAndAllowsIndependentRemoval() throws Exception {
        mvc.perform(save(key,0,BODY)).andExpect(status().isOk());
        String entry = db.queryForObject("SELECT entry_id FROM preference.pantry_input_entry WHERE user_id=?",
                String.class,user);
        db.update("""
                UPDATE preference.pantry_input_entry SET mapping_status='MAPPED',mapping_revision=1,
                       mapping_evidence='{"method":"APPROVED_ALIAS","mappingPolicyVersion":"test-v1",
                                          "evidenceRef":"test-salt","reasonCode":"TEST"}',
                       pantry_item_id='salt',dictionary_version='p1'
                WHERE entry_id=?
                """,entry);
        db.update("UPDATE preference.user_preference SET pantry_revision=2 WHERE user_id=?",user);
        mvc.perform(save(UUID.randomUUID().toString(),2,BODY.replace("  집  된장 ","집 된장")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[1].entryId").value(entry))
                .andExpect(jsonPath("$.data.items[1].mappingStatus").value("MAPPED"));
        mvc.perform(save(UUID.randomUUID().toString(),3,BODY.replace("\"salt\"","")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalCount").value(1))
                .andExpect(jsonPath("$.data.items[0].entryId").value(entry))
                .andExpect(jsonPath("$.data.items[0].pantryItemId").value("salt"));
    }

    @Test
    void retiredStandardsAreHiddenAndReleasedOnReplacement() throws Exception {
        db.update("""
                INSERT INTO preference.pantry_item(pantry_item_id,name,category,dictionary_version)
                VALUES ('retired','구 양념','BASIC','p1'),('reclassified','구 소스','POWDER_SAUCE','p1')
                """);
        String initial = BODY.replace("\"salt\"", "\"salt\",\"retired\",\"reclassified\"");
        mvc.perform(save(key,0,initial)).andExpect(status().isOk()).andExpect(jsonPath("$.data.totalCount").value(4));
        db.update("UPDATE preference.pantry_item SET active=false WHERE pantry_item_id='retired'");
        db.update("UPDATE preference.pantry_item SET category='ETC' WHERE pantry_item_id='reclassified'");

        mvc.perform(get(MINE).header("X-User-Id",user)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalCount").value(2))
                .andExpect(jsonPath("$.data.items[0].pantryItemId").value("salt"))
                .andExpect(jsonPath("$.data.items[1].name").value("  집  된장 "));
        mvc.perform(save(key,0,initial)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalCount").value(2));
        mvc.perform(save(UUID.randomUUID().toString(),1,BODY.replace("\"salt\"", "\"salt\",\"paste\"")))
                .andExpect(status().isOk()).andExpect(header().string("ETag","\"2\""))
                .andExpect(jsonPath("$.data.totalCount").value(3));
        assertThat(db.queryForList("""
                SELECT pantry_item_id FROM preference.user_pantry_item WHERE user_id=? AND NOT owned
                """,String.class,user)).containsExactlyInAnyOrder("retired","reclassified");
    }

    @Test
    void concurrentEditorsCannotOverwriteEachOther() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            var first = pool.submit(() -> edit(barrier, BODY));
            var second = pool.submit(() -> edit(barrier, BODY.replace("salt","paste")));
            var salt = first.get(60,TimeUnit.SECONDS);
            var paste = second.get(60,TimeUnit.SECONDS);
            boolean saltWon = salt.andReturn().getResponse().getStatus() == 200;
            (saltWon ? salt : paste).andExpect(status().isOk()).andExpect(header().string("ETag","\"1\""));
            (saltWon ? paste : salt).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));
            mvc.perform(get(MINE).header("X-User-Id",user)).andExpect(status().isOk())
                    .andExpect(header().string("ETag","\"1\""))
                    .andExpect(jsonPath("$.data.totalCount").value(2))
                    .andExpect(jsonPath("$.data.items[0].pantryItemId").value(saltWon ? "salt" : "paste"));
            assertThat(db.queryForObject("SELECT count(*) FROM preference.command_receipt WHERE user_id=?",
                    Integer.class,user)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private ResultActions edit(CyclicBarrier barrier, String body) throws Exception {
        barrier.await();
        return mvc.perform(save(UUID.randomUUID().toString(),0,body));
    }
}

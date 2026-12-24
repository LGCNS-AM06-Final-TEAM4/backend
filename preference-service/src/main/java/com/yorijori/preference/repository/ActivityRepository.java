package com.yorijori.preference.repository;

import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Repository
@RequiredArgsConstructor
public class ActivityRepository {
    private final JdbcTemplate db;
    private final JsonMapper json;

    public record Head(String user, long epoch, long revision, long fence, long event, long change) {}
    public record Checkpoint(long revision, long event, long change, int version, JsonNode state) {}
    public record Change(long ord, long revision, String type, String confirmed, boolean legacyScope,
                         boolean validWishes, String dates) {}
    public record Action(long ord, String id, LocalDate date) {}

    public Head lock(String user) {
        return db.queryForObject("""
                SELECT preference_epoch,authority_revision,reset_fence,next_event_ord-1,next_change_ord-1
                FROM preference.user_preference WHERE user_id=? FOR UPDATE
                """, (r,i) -> new Head(user,r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5)),user);
    }

    public Checkpoint checkpoint(Head h) {
        return db.query("""
                SELECT authority_revision,through_event_ord,through_change_ord,
                       CASE WHEN state='{"generalDays":[],"priceDays":[],"modalDays":[]}'::jsonb
                                   AND through_event_ord=?
                              OR state->>'checksum'=encode(sha256(convert_to((state-'checksum')::text,'UTF8')),'hex')
                            THEN format_version ELSE -1 END,state
                FROM preference.preference_checkpoint WHERE user_id=? AND preference_epoch=?
                """, (r,i) -> new Checkpoint(r.getLong(1),r.getLong(2),r.getLong(3),r.getInt(4),
                json.readTree(r.getString(5))),h.fence(),h.user(),h.epoch()).stream().findFirst().orElse(null);
    }

    public List<Action> actions(Head h, long after) {
        return db.query("""
                SELECT event_ord,action_id,activity_date FROM preference.swipe_action
                WHERE user_id=? AND preference_epoch=? AND status='CONFIRMED' AND event_ord>?
                ORDER BY event_ord
                """, (r,i) -> new Action(r.getLong(1),r.getString(2),r.getObject(3,LocalDate.class)),
                h.user(),h.epoch(),after);
    }

    // 구형 SCOPE는 영수증을 먼저 확인한다. 찜 해제는 ADD가 속한 세대와 활동일을 따른다.
    public List<Change> changes(Head h, long after) {
        return db.query("""
                SELECT j.change_ord,j.authority_revision,j.change_type,
                       coalesce(j.payload->>'confirmedActionId',c.response_payload#>>'{body,confirmedActionId}'),
                       j.change_type='SCOPE' AND NOT jsonb_exists(j.payload,'confirmedActionId')
                         AND c.command_id IS NULL,
                       w.ids=j.payload->'eventIds' AND w.valid,w.dates
                FROM preference.preference_change_journal j
                LEFT JOIN preference.command_receipt c ON j.change_type='SCOPE'
                  AND c.user_id=j.user_id AND c.preference_epoch=j.preference_epoch AND c.command_id=j.reference_id
                LEFT JOIN LATERAL (
                    SELECT jsonb_agg(e.event_id ORDER BY e.product_id) ids,
                           bool_and(a.event_id IS NOT NULL AND a.preference_epoch<=e.preference_epoch
                             AND e.event_type=CASE WHEN j.change_type='WISH_ADD' THEN 'ADD' ELSE 'REMOVE' END) valid,
                           jsonb_agg(DISTINCT a.activity_date) FILTER (WHERE a.preference_epoch=j.preference_epoch) dates
                    FROM preference.wishlist_event e LEFT JOIN preference.wishlist_event a
                      ON a.event_id=coalesce(e.related_add_event_id,e.event_id) AND a.user_id=e.user_id
                      AND a.product_id=e.product_id AND a.event_type='ADD'
                    WHERE j.change_type IN ('WISH_ADD','WISH_REMOVE','WISH_BATCH_REMOVE')
                      AND e.user_id=j.user_id AND e.preference_epoch=j.preference_epoch AND e.command_id=j.reference_id
                ) w ON true
                WHERE j.user_id=? AND j.preference_epoch=? AND j.change_ord>? ORDER BY j.change_ord
                """, (r,i) -> new Change(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),
                r.getBoolean(5),r.getBoolean(6),r.getString(7)),h.user(),h.epoch(),after);
    }

    public enum Channel {
        GENERAL("general"), PRICE("price"), MODAL("modal");
        public final String key;
        Channel(String key) { this.key = key; }
    }

    public void replace(Head h, Channel channel, JsonNode days) {
        String table = "preference." + channel.key + "_activity_day";
        db.update("DELETE FROM " + table + " WHERE user_id=? AND preference_epoch=?",h.user(),h.epoch());
        if (!days.isEmpty()) {
            db.update("""
                    INSERT INTO %s(user_id,preference_epoch,activity_date,bucket_payload,last_event_ord)
                    SELECT ?,?,(d->>'date')::date,d->'bucket',? FROM jsonb_array_elements(?::jsonb) d
                    """.formatted(table),h.user(),h.epoch(),h.event(),days.toString());
        }
    }

    public void save(Head h, JsonNode state) {
        db.update("""
                INSERT INTO preference.preference_checkpoint
                    (user_id,preference_epoch,authority_revision,through_event_ord,through_change_ord,format_version,state)
                SELECT ?,?,?,?,?,1,payload || jsonb_build_object('checksum',
                    encode(sha256(convert_to(payload::text,'UTF8')),'hex'))
                FROM (SELECT ?::jsonb payload) snapshot
                ON CONFLICT (preference_epoch,user_id) DO UPDATE SET
                    authority_revision=excluded.authority_revision,through_event_ord=excluded.through_event_ord,
                    through_change_ord=excluded.through_change_ord,format_version=1,state=excluded.state,created_at=now()
                """,h.user(),h.epoch(),h.revision(),h.event(),h.change(),state.toString());
    }
}

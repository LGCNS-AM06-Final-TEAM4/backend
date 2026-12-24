package com.yorijori.preference.repository;

import com.yorijori.preference.domain.WishProduct;
import com.yorijori.preference.dto.WishCommand;
import com.yorijori.preference.dto.WishCommand.Target;
import com.yorijori.preference.repository.HomeRepository.State;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

@Repository
@RequiredArgsConstructor
public class WishRepository {
    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate named;
    private final JsonMapper json;

    public record Row(Target target, Instant addedAt) {}

    public List<Row> rows(String user, List<String> ids) {
        String sql = """
                SELECT product_id,active_add_event_id,revision,added_at
                FROM preference.wishlist WHERE user_id=:user
                """;
        if (ids != null) sql += " AND product_id IN (:ids)";
        return named.query(sql + " ORDER BY added_at DESC,revision DESC,product_id COLLATE \"C\"",
                Map.of("user",user,"ids",ids == null ? List.of() : ids),
                (r,i) -> new Row(new Target(r.getString(1),r.getString(2),r.getString(3)),r.getTimestamp(4).toInstant()));
    }

    public int count(String user) {
        return db.queryForObject("SELECT count(*) FROM preference.wishlist WHERE user_id=?",Integer.class,user);
    }

    public Target add(State u, WishCommand c, WishProduct product) {
        String id = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO preference.wishlist_event
                    (event_id,user_id,command_id,product_id,event_type,preference_epoch,activity_date,signal,
                     frozen_attribute_ids,dictionary_version,scoring_policy_version)
                VALUES (?,?,?,?,'ADD',?,(now() AT TIME ZONE 'Asia/Seoul')::date,1.5,?::jsonb,?,'wishlist-taste-e-w04-v1')
                """,id,u.user(),c.key(),product.productId(),u.epoch(),json.writeValueAsString(product.attributeIds()),
                product.dictionaryVersion());
        db.update("""
                INSERT INTO preference.wishlist(product_id,user_id,active_add_event_id,added_at,revision)
                VALUES (?,?,?,now(),?)
                """,product.productId(),u.user(),id,u.revision()+1);
        return new Target(product.productId(),id,Long.toString(u.revision()+1));
    }

    // 현재 행이 없어도 마지막 ADD와 그 판, REMOVE 링크가 모두 일치할 때만 해제 성공을 증명한다.
    public boolean removed(String user, Target target) {
        return Boolean.TRUE.equals(db.query("""
                SELECT a.event_id=? AND j.authority_revision=? AND EXISTS (
                    SELECT 1 FROM preference.wishlist_event r WHERE r.user_id=a.user_id AND r.product_id=a.product_id
                      AND r.event_type='REMOVE' AND r.related_add_event_id=a.event_id)
                FROM preference.wishlist_event a JOIN preference.preference_change_journal j
                  ON j.user_id=a.user_id AND j.reference_id=a.command_id AND j.change_type='WISH_ADD'
                WHERE a.user_id=? AND a.product_id=? AND a.event_type='ADD'
                ORDER BY j.authority_revision DESC LIMIT 1
                """,(r,i) -> r.getBoolean(1),target.activeAddEventId(),Long.parseLong(target.wishlistRevision()),
                user,target.productId()).stream().findFirst().orElse(false));
    }

    public boolean remove(State u, WishCommand c, Target t) {
        return db.update("""
                WITH removed AS (
                    DELETE FROM preference.wishlist WHERE user_id=? AND product_id=? AND active_add_event_id=?
                        AND revision=? RETURNING active_add_event_id,user_id,product_id
                )
                INSERT INTO preference.wishlist_event
                    (event_id,user_id,command_id,product_id,event_type,related_add_event_id,preference_epoch,
                     activity_date,signal,frozen_attribute_ids,dictionary_version,scoring_policy_version)
                SELECT ?,a.user_id,?,a.product_id,'REMOVE',a.event_id,?,(now() AT TIME ZONE 'Asia/Seoul')::date,
                       -a.signal,a.frozen_attribute_ids,a.dictionary_version,a.scoring_policy_version
                FROM removed r JOIN preference.wishlist_event a ON a.event_id=r.active_add_event_id
                    AND a.product_id=r.product_id AND a.user_id=r.user_id AND a.event_type='ADD'
                """,u.user(),t.productId(),t.activeAddEventId(),Long.parseLong(t.wishlistRevision()),
                UUID.randomUUID().toString(),c.key(),u.epoch()) == 1;
    }

    public void journal(State u, WishCommand command) {
        db.update("""
                UPDATE preference.user_preference SET authority_revision=authority_revision+1,
                   next_change_ord=next_change_ord+1,updated_at=now() WHERE user_id=?
                """,u.user());
        db.update("""
                INSERT INTO preference.preference_change_journal
                    (change_ord,user_id,preference_epoch,authority_revision,change_type,reference_id,payload)
                SELECT next_change_ord-1,user_id,preference_epoch,authority_revision,?,?,
                       jsonb_build_object('eventIds',(SELECT jsonb_agg(event_id ORDER BY product_id)
                         FROM preference.wishlist_event WHERE user_id=? AND command_id=?))
                  FROM preference.user_preference WHERE user_id=?
                """,command.operation().name(),command.key(),u.user(),command.key(),u.user());
    }
}

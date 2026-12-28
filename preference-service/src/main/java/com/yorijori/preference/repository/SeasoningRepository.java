package com.yorijori.preference.repository;

import com.yorijori.preference.dto.Seasonings.Item;
import com.yorijori.preference.dto.Seasonings.Standard;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class SeasoningRepository {
    private final JdbcTemplate db;
    static final String SELECTABLE = "p.active AND p.category IN ('BASIC','PASTE','POWDER_SAUCE')";

    // 보관함 표시와 AI 전달에서 동일한 검수 기준을 사용한다.
    static final String REVIEWED = """
            e.mapping_status='MAPPED' AND e.mapping_revision>0
            AND e.mapping_evidence->>'method' IN ('EXACT_DICTIONARY','APPROVED_ALIAS','REVIEWED_MANUAL')
            AND NOT EXISTS (
                SELECT 1 FROM (VALUES ('mappingPolicyVersion'),('evidenceRef'),('reasonCode')) AS required(field)
                WHERE jsonb_typeof(e.mapping_evidence->field) IS DISTINCT FROM 'string'
                   OR btrim(e.mapping_evidence->>field)=''
            )
            AND p.dictionary_version=e.dictionary_version AND %s
            """.formatted(SELECTABLE);

    public List<Standard> standards(boolean lock) {
        return db.query("""
                SELECT pantry_item_id,name,category FROM preference.pantry_item p
                WHERE %s
                ORDER BY category,name,pantry_item_id
                """.formatted(SELECTABLE) + (lock ? " FOR SHARE" : ""),
                (r,n) -> new Standard(r.getString(1), r.getString(2), r.getString(3)));
    }

    public long revision(String user) {
        return db.queryForObject("""
                SELECT coalesce((SELECT pantry_revision FROM preference.user_preference WHERE user_id=?),0)
                """, Long.class, user);
    }

    public List<Item> items(String user) {
        return items(user, false);
    }

    // 전체 교체 시 화면에서 제외된 표준 항목도 기존 보유분에 포함해야 owned=false로 해제된다.
    public List<Item> itemsForReplacement(String user) {
        return items(user, true);
    }

    private List<Item> items(String user, boolean includeRetired) {
        return db.query("""
                SELECT p.pantry_item_id,p.name,p.category,NULL AS entry_id,'MAPPED',p.dictionary_version
                FROM preference.user_pantry_item h JOIN preference.pantry_item p USING(pantry_item_id)
                WHERE h.user_id=? AND h.owned AND (? OR (%s))
                UNION ALL
                SELECT p.pantry_item_id,e.raw_text,p.category,e.entry_id,
                       CASE WHEN e.mapping_status='MAPPED' AND p.pantry_item_id IS NULL THEN 'STALE'
                            ELSE e.mapping_status END,p.dictionary_version
                FROM preference.pantry_input_entry e
                LEFT JOIN preference.pantry_item p ON p.pantry_item_id=e.pantry_item_id AND %s
                WHERE e.user_id=? AND e.owned
                ORDER BY entry_id NULLS FIRST,category,name,pantry_item_id
                """.formatted(SELECTABLE, REVIEWED),
                (r,n) -> new Item(r.getString(1), r.getString(2), r.getString(3),
                        r.getString(4), r.getString(5), r.getString(6)), user, includeRetired, user);
    }

    public void setStandard(String user, String id, boolean owned) {
        db.update("""
                INSERT INTO preference.user_pantry_item(user_id,pantry_item_id,owned) VALUES (?,?,?)
                ON CONFLICT (user_id,pantry_item_id) DO UPDATE SET owned=excluded.owned,updated_at=now()
                """, user, id, owned);
    }

    public void addCustom(String user, String raw, String searchKey) {
        db.update("""
                INSERT INTO preference.pantry_input_entry
                    (entry_id,user_id,raw_text,search_key,normalization_policy_version)
                VALUES (?,?,?,?,'nfc-space-v1')
                """, UUID.randomUUID().toString(), user, raw, searchKey);
    }

    public void updateCustom(String user, String entry, String raw, boolean owned) {
        db.update("""
                UPDATE preference.pantry_input_entry
                SET raw_text=?,owned=?,entry_revision=entry_revision+1,updated_at=now()
                WHERE user_id=? AND entry_id=?
                """, raw, owned, user, entry);
    }

    public record Receipt(String hash, Long applied) {}

    public Optional<Receipt> receipt(String user, UUID key) {
        return db.query("""
                SELECT request_hash,(response_payload->>'appliedPantryRevision')::bigint
                FROM preference.command_receipt WHERE user_id=? AND command_id=?
                """, (r,n) -> new Receipt(r.getString(1), r.getObject(2, Long.class)),
                user, key.toString()).stream().findFirst();
    }

    public void saveRevision(String user, UUID key, String hash, long epoch, long revision) {
        db.update("UPDATE preference.user_preference SET pantry_revision=?,updated_at=now() WHERE user_id=?",
                revision, user);
        db.update("""
                INSERT INTO preference.command_receipt(command_id,user_id,request_hash,preference_epoch,response_payload)
                VALUES (?,?,?,?,jsonb_build_object('operation','PREF-032','appliedPantryRevision',?::bigint))
                """, key.toString(), user, hash, epoch, revision);
    }
}

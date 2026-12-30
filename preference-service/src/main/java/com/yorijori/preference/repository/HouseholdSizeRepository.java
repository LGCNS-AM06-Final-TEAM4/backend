package com.yorijori.preference.repository;

import com.yorijori.preference.dto.HouseholdSize.Applied;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 조합 기본 인원. known을 뺀 나머지는 사용자 행을 잠근 트랜잭션 안에서만 호출한다. */
@Repository
@RequiredArgsConstructor
public class HouseholdSizeRepository {
    private final JdbcTemplate db;

    /** @param size 직접 저장한 기본 인원. 없으면 null */
    public record Saved(long version, String band, Integer size) {}

    /** @param applied 다른 API가 남긴 기록이면 null */
    public record Receipt(String hash, Applied applied) {}

    public boolean known(String user) {
        return db.queryForObject("SELECT EXISTS (SELECT 1 FROM preference.user_preference WHERE user_id=?)",
                Boolean.class, user);
    }

    public Optional<Saved> find(String user) {
        return db.query("""
                SELECT revision,household_size_band,household_size FROM preference.onboarding
                 WHERE user_id=? AND completed_at IS NOT NULL
                """, (r, n) -> new Saved(r.getLong(1), r.getString(2), r.getObject(3, Integer.class)), user)
                .stream().findFirst();
    }

    /** 가구 범주와 안전·추천 판은 그대로 두고 프로필 판만 올린다. */
    public void update(String user, Integer size) {
        db.update("""
                UPDATE preference.onboarding SET household_size=?,revision=revision+1,updated_at=CURRENT_TIMESTAMP
                 WHERE user_id=?
                """, size, user);
    }

    public Optional<Receipt> receipt(String user, UUID key) {
        return db.query("""
                SELECT request_hash,(response_payload->>'householdSize')::int,
                       (response_payload->>'appliedProfileVersion')::bigint
                  FROM preference.command_receipt WHERE user_id=? AND command_id=?
                """, (r, n) -> {
            var size = r.getObject(2, Integer.class);
            var version = r.getObject(3, Long.class);
            return new Receipt(r.getString(1), size == null || version == null ? null : new Applied(size, version));
        }, user, key.toString()).stream().findFirst();
    }

    /** 취향 초기화는 body 키가 있는 기록만 비운다. 초기화 뒤에도 원래 결과를 돌려주도록 최상위에 저장한다. */
    public void saveReceipt(String user, UUID key, String hash, long epoch, Applied applied) {
        db.update("""
                INSERT INTO preference.command_receipt(command_id,user_id,request_hash,preference_epoch,response_payload)
                VALUES (?,?,?,?,jsonb_build_object('operation','PREF-I02','householdSize',?::int,
                                                   'appliedProfileVersion',?::bigint))
                """, key.toString(), user, hash, epoch, applied.householdSize(), applied.version());
    }
}

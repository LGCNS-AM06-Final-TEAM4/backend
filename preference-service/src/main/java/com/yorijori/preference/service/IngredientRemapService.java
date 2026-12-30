package com.yorijori.preference.service;

import com.yorijori.preference.domain.CatalogRelease;
import com.yorijori.preference.repository.CatalogReplicaRepository.Applied;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.repository.ProfileRepository;
import com.yorijori.preference.repository.ProfileRepository.Row;
import com.yorijori.preference.service.IngredientMappings.Verdict;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 추천판과 같은 트랜잭션에서 사용자별 재료 제약의 적용 결과를 갱신한다. 등록 원본은 바꾸지 않는다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class IngredientRemapService {
    private final ProfileRepository profiles;
    private final ProfileService safety;
    private final HomeRepository home;
    private final IngredientMappings mappings;
    private final IngredientSettlement settlement;

    /**
     * 판정 건수. 개인 식별 정보는 담지 않는다.
     *
     * @param users 활성 재료 제약이 있는 사용자
     * @param changedUsers 유효 결과가 바뀌어 안전 버전을 올린 사용자
     * @param unresolvedUsers 하나라도 미해결이라 추천 공급을 멈춘 사용자
     * @param excludedUsers 탈퇴해 판정하지 않은 사용자
     * @param resolved 해결한 제약 수. DIRECT·CONFIRMED·PENDING·STAGED_SAFETY별로 센다
     * @param unresolved 미해결 제약 수. 연결이 끊긴 제약은 BROKEN으로 센다
     * @param reasons 미해결 이유별 제약 수. 판정 자체가 실패하면 ENGINE_FAILED다
     */
    public record Report(String target, int users, int changedUsers, int unresolvedUsers, int excludedUsers,
                         Map<String, Integer> resolved, Map<String, Integer> unresolved, Map<String, Integer> reasons) {}

    /**
     * 받은 추천판과 대응표를 대조한다. 재료판이 바뀌는데 맞지 않으면 예외로 전환을 막는다.
     * 적용 중인 재료판이면 막지 않고 그 대응표만 쓰지 않는다. 막으면 다시 시작한 뒤 제약이 없는 사용자까지 멈춘다.
     * 재료판이 없어진 전환은 막지 않고 제약 사용자의 공급을 멈춘다.
     */
    void verify(Optional<Applied> expected, CatalogRelease release) {
        String target = release.ingredientRelease();
        if (target == null) return;
        boolean same = expected.map(Applied::ingredientRelease).filter(target::equals).isPresent();
        // 지킬 이전 판이 없거나 재료판이 그대로면 다른 판의 대응표를 미리 두었다고 공급을 멈추지 않는다.
        if ((same || expected.isEmpty()) && mappings.unrelated(target)) return;
        var ids = new HashSet<String>();
        release.items().forEach(item -> item.path("ingredientIds").forEach(id -> ids.add(id.asString())));
        // 이미 유효하게 쓰는 재료를 활성이 아니라고 하면 같은 판의 파일로 볼 수 없다.
        if (same) profiles.ingredients().values().forEach(rows -> rows.stream()
                .filter(row -> row.appliedTo(target) && row.blocked() == null)
                .forEach(row -> ids.add(row.applied().target().semanticId())));
        try {
            mappings.verify(target, ids);
        } catch (CatalogRelease.ValidationFailure e) {
            if (!same) throw e;
            log.error("적용 중인 재료판과 맞지 않아 재료 대응표를 쓰지 않습니다. 기존 결과는 유지합니다. ({})", e.getMessage());
        }
    }

    /** 전환 전 영향 조사. 아무것도 바꾸지 않는다. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report survey(String target) {
        var users = profiles.ingredients();
        return report(target, users, judge(users, target, true), 0);
    }

    /**
     * 같은 판을 다시 적용해도 결과가 같은 사용자는 건드리지 않는다. 같은 재료판의 대응표를 보완했으면 달라진 사용자만 바뀐다.
     * 사용자 행, 적용판 행 순서로 잠근다. 재료 제약을 저장하는 요청도 같은 순서를 쓴다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Report remap(Optional<Applied> expected, CatalogRelease release) {
        String target = release.ingredientRelease();
        // 철회 뒤에는 직전 판을 알 수 없다. 속성 사전이 바뀌면 AI에 주는 제약의 사전판도 바뀐다.
        boolean unknown = expected.isEmpty() || !expected.get().dictionary().equals(release.dictionary());
        boolean same = !unknown && Objects.equals(expected.get().ingredientRelease(), target);

        List<String> locked;
        if (same) {
            var users = profiles.ingredients();
            var verdicts = judge(users, target, false);
            locked = profiles.lockUsers(users.keySet().stream().filter(user ->
                    pending(users.get(user), verdicts.get(user))).toList());
            profiles.lockRelease();
        } else {
            locked = new ArrayList<>(profiles.lockIngredientUsers());
            locked.addAll(profiles.lockLateIngredientUsers(locked));
        }

        var users = profiles.ingredients();
        var verdicts = judge(users, target, false);
        int changed = 0;
        for (String user : locked) {
            var rows = users.get(user);
            // 잠그는 동안 탈퇴했거나 제약을 모두 해제한 사용자다.
            if (rows == null) continue;
            settlement.save(rows, verdicts.get(user));
            boolean differs = differs(rows, verdicts.get(user));
            if (differs) profiles.advanceProfile(user);
            if (unknown || differs) {
                change(user, target);
                changed++;
            }
        }
        // 대응표를 대조하기 전에 판정한 등록이 늦게 커밋됐으면 되돌리고 다음 동기화에서 함께 처리한다.
        var handled = new HashSet<>(locked);
        CatalogRelease.check(users.keySet().stream().allMatch(user -> handled.contains(user)
                || same && !pending(users.get(user), verdicts.get(user))), "concurrent ingredient constraint");
        return report(target, users, verdicts, changed);
    }

    private Map<String, Map<String, Verdict>> judge(Map<String, List<Row>> users, String target, boolean preview) {
        var result = new TreeMap<String, Map<String, Verdict>>();
        users.forEach((user, rows) -> result.put(user,
                preview ? mappings.preview(rows, target) : mappings.judge(rows, target)));
        return result;
    }

    private static boolean differs(List<Row> rows, Map<String, Verdict> verdicts) {
        return rows.stream().anyMatch(row -> !Objects.equals(row.effective(), verdicts.get(row.key()).semanticId()));
    }

    private static boolean pending(List<Row> rows, Map<String, Verdict> verdicts) {
        return differs(rows, verdicts) || verdicts.values().stream().anyMatch(Verdict::write);
    }

    private void change(String user, String target) {
        var profile = profiles.find(user).orElseThrow();
        var after = safety.safety(profile, profiles.constraints(user, profile.epoch()).stream()
                .map(row -> row.at(target)).toList());
        profiles.advanceSafety(user);
        profiles.discardPrepared(user);
        // 대량 전환에서 추천 계산을 한꺼번에 예약하지 않는다. 다음 조회가 새 판으로 다시 만든다.
        home.invalidateTail(user, false);
        profiles.publishSafety(user, after.codes(), after.retainedIngredients());
    }

    private Report report(String target, Map<String, List<Row>> users, Map<String, Map<String, Verdict>> verdicts, int changed) {
        var resolved = new TreeMap<String, Integer>();
        var unresolved = new TreeMap<String, Integer>();
        var reasons = new TreeMap<String, Integer>();
        int blocked = 0;
        for (var entry : users.entrySet()) {
            boolean ready = true;
            for (var row : entry.getValue()) {
                var verdict = verdicts.get(entry.getKey()).get(row.key());
                String state = !row.linked() ? "BROKEN" : row.action() == null ? "DIRECT" : row.action();
                if (verdict.applied() != null) {
                    resolved.merge(state, 1, Integer::sum);
                } else {
                    ready = false;
                    unresolved.merge(state, 1, Integer::sum);
                    reasons.merge(verdict.reason(), 1, Integer::sum);
                }
            }
            if (!ready) blocked++;
        }
        return new Report(target, users.size(), changed, blocked, profiles.withdrawnIngredientUsers(),
                resolved, unresolved, reasons);
    }
}

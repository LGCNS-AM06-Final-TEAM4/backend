package com.yorijori.preference.service;

import static com.yorijori.preference.domain.CatalogRelease.check;

import com.yorijori.preference.domain.CatalogRelease.ValidationFailure;
import com.yorijori.preference.ingredient.IngredientMapping;
import com.yorijori.preference.ingredient.IngredientMapping.Applied;
import com.yorijori.preference.ingredient.IngredientMapping.Constraint;
import com.yorijori.preference.ingredient.IngredientMapping.Outcome;
import com.yorijori.preference.ingredient.IngredientMapping.Reason;
import com.yorijori.preference.ingredient.IngredientMapping.Ref;
import com.yorijori.preference.ingredient.IngredientMapping.State;
import com.yorijori.preference.ingredient.IngredientMapping.UserResult;
import com.yorijori.preference.repository.ProfileRepository.Row;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 배포할 때 받은 승인 대응표로 제약을 판정한다. 파일은 시작할 때 한 번 읽는다.
 *
 * <p>대응표가 없거나 받은 추천판과 아직 대조하지 않았으면 등록판과 대상판이 같은 제약과 이미 그 판에 적용한 기록만 인정한다.
 */
@Slf4j
@Component
class IngredientMappings {
    static final String FAILED = "ENGINE_FAILED";

    /** applied가 null이면 미해결이고 reason에 이유가 있다. write는 저장된 기록과 달라 다시 써야 하는지다. */
    record Verdict(Applied applied, String reason, boolean write) {
        String semanticId() { return applied == null ? null : applied.target().semanticId(); }
    }

    private final IngredientMapping forward;
    private final IngredientMapping reverse;
    private final boolean broken;
    /** 받은 추천판과 대조를 마친 재료판. 여기 없는 판에는 대응표를 쓰지 않는다. */
    private final Set<String> verified = ConcurrentHashMap.newKeySet();

    @Autowired
    IngredientMappings(@Value("${preference.ingredient-mapping.file:}") String file,
                       @Value("${preference.ingredient-mapping.sha256:}") String digest,
                       @Value("${preference.ingredient-mapping.reverse-file:}") String reverseFile,
                       @Value("${preference.ingredient-mapping.reverse-sha256:}") String reverseDigest) {
        IngredientMapping main = null;
        IngredientMapping back = null;
        boolean failed = false;
        try {
            check(!file.isBlank() || reverseFile.isBlank(), "reverse ingredient mapping without forward");
            if (!file.isBlank()) main = IngredientMapping.load(Path.of(file), digest);
            if (!reverseFile.isBlank()) back = IngredientMapping.load(Path.of(reverseFile), reverseDigest);
            // 정반대 판의 파일인지 전환 전에 확인한다.
            if (main != null) main.rollback(List.of(), back);
        } catch (RuntimeException e) {
            log.error("재료 대응표를 사용할 수 없어 재료판 전환을 막습니다. ({})",
                    e instanceof ValidationFailure ? e.getMessage() : e.getClass().getSimpleName());
            failed = true;
        }
        forward = failed ? null : main;
        reverse = failed ? null : back;
        broken = failed;
    }

    /** 정상 파일이지만 이 재료판과 상관없는 판의 대응표인지. 다음 전환용으로 미리 둔 파일이 그렇다. */
    boolean unrelated(String target) {
        return forward != null && !forward.sourceRelease().equals(target) && !forward.targetRelease().equals(target);
    }

    /**
     * 받은 추천판과 대응표를 대조한다. 맞지 않으면 예외를 던지고, 다시 맞을 때까지 이 판에는 대응표를 쓰지 않는다.
     * 사용자별 미해결은 여기서 보지 않는다.
     */
    void verify(String target, Collection<String> ingredientIds) {
        try {
            check(!broken, "ingredient mapping");
            if (forward == null) return;
            if (forward.sourceRelease().equals(target)) forward.verifySource(target, ingredientIds);
            else forward.verifyTarget(target, ingredientIds);
            verified.add(target);
        } catch (ValidationFailure e) {
            verified.remove(target);
            throw e;
        }
    }

    /** 한 사용자의 재료 제약 전부를 대상판으로 판정한다. target이 null이면 유효한 재료판을 모르는 상태다. */
    Map<String, Verdict> judge(List<Row> rows, String target) {
        return judge(rows, target, target != null && verified.contains(target));
    }

    /** 전환 전 조사. 추천판과 대조하지 않은 대응표도 써서 예상 결과를 낸다. 저장에는 쓰지 않는다. */
    Map<String, Verdict> preview(List<Row> rows, String target) {
        return judge(rows, target, true);
    }

    private Map<String, Verdict> judge(List<Row> rows, String target, boolean usable) {
        var result = new LinkedHashMap<String, Verdict>();
        if (target == null) {
            rows.forEach(row -> result.put(row.key(), new Verdict(null, "RELEASE_UNKNOWN", false)));
            return result;
        }
        // 연결 행동이 끊긴 제약은 이전 적용 기록이 있어도 근거로 쓰지 않는다.
        rows.stream().filter(row -> !row.linked())
                .forEach(row -> result.put(row.key(), new Verdict(null, "SOURCE_BROKEN", false)));
        var linked = rows.stream().filter(Row::linked).toList();
        boolean ahead = forward != null && forward.targetRelease().equals(target);
        if (!usable || forward == null || unrelated(target)) {
            linked.forEach(row -> result.put(row.key(), withoutMapping(row, target)));
            return result;
        }
        var judgeable = linked.stream().filter(row -> !stopped(row, target)).toList();
        linked.stream().filter(row -> stopped(row, target))
                .forEach(row -> result.put(row.key(), new Verdict(null, row.blocked(), false)));
        try {
            var constraints = judgeable.stream().map(row -> new Constraint(row.key(),
                    row.action() == null ? State.DIRECT : State.valueOf(row.action()), original(row), row.applied())).toList();
            UserResult judged = ahead ? forward.judge(constraints) : forward.rollback(constraints, reverse);
            for (int i = 0; i < judgeable.size(); i++) {
                var row = judgeable.get(i);
                var decision = judged.decisions().get(i);
                boolean unresolved = decision.outcome() == Outcome.UNRESOLVED;
                String reason = unresolved ? decision.reason().name() : null;
                // 이전 판으로 돌아가다 찾은 충돌도 남겨야 다른 대응표로 바꿨을 때 앞의 결과를 다시 쓰지 않는다.
                boolean write = unresolved ? (row.appliedTo(target) || decision.reason() == Reason.EVIDENCE_CONFLICT)
                        && !reason.equals(row.blocked())
                        : decision.outcome() == Outcome.APPLY || row.blocked() != null;
                result.put(row.key(), new Verdict(decision.applied(), reason, write));
            }
        } catch (RuntimeException e) {
            // 한 사용자의 데이터 이상이 다른 사용자의 전환을 막지 않게 한다. 예외 메시지에는 입력값이 있을 수 있다.
            log.warn("재료 제약 판정 실패 ({})", e.getClass().getSimpleName());
            judgeable.forEach(row -> result.put(row.key(), new Verdict(null, FAILED,
                    row.appliedTo(target) && !FAILED.equals(row.blocked()))));
        }
        return result;
    }

    /**
     * 적용 결과가 부정돼 멈춘 제약은 그 결과를 다음 판정의 근거로 쓸 수 없다.
     * 같은 두 판의 대응표로 다시 판정하거나 등록 당시 판으로 돌아갈 때만 풀 수 있다.
     */
    private boolean stopped(Row row, String target) {
        if (row.blocked() == null || target.equals(row.value().dictionary())) return false;
        return !forward.targetRelease().equals(row.applied().target().releaseVersion())
                || !forward.sourceRelease().equals(row.applied().source().releaseVersion());
    }

    private static Ref original(Row row) {
        return new Ref(row.value().dictionary(), row.value().id());
    }

    private static Verdict withoutMapping(Row row, String target) {
        if (row.appliedTo(target)) {
            return row.blocked() == null ? new Verdict(row.applied(), null, false) : new Verdict(null, row.blocked(), false);
        }
        var original = original(row);
        if (target.equals(original.releaseVersion()) && original.semanticId() != null) {
            return new Verdict(new Applied(original, original, IngredientMapping.SAME_RELEASE), null, true);
        }
        return new Verdict(null, original.releaseVersion() == null ? "ORIGIN_UNKNOWN" : "MAPPING_UNAVAILABLE", false);
    }
}

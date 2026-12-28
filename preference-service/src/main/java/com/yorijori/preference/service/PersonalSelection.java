package com.yorijori.preference.service;

import com.yorijori.preference.service.PersonalRanking.Category;
import com.yorijori.preference.service.PersonalRanking.Ranked;
import java.util.*;

/** 전체 내 취향 ON 전용. 슬롯을 미리 계산해도 실제 노출 순번은 변경하지 않는다. */
final class PersonalSelection {
    enum Slot { PERSONAL, EXPLORE }
    enum Reason { PERSONAL_RANK, POPULAR_RANK, PERSONALIZED_FALLBACK }
    sealed interface Result permits Pick, Stop {}
    enum Stop implements Result { DATA_NOT_READY, RETRY, EXHAUSTED }

    record Pick(long ordinal, Ranked candidate, Reason reason, int level) implements Result {
        Slot requested() {
            return exploration(ordinal) ? Slot.EXPLORE : Slot.PERSONAL;
        }

        Slot actual() {
            return reason == Reason.POPULAR_RANK ? Slot.EXPLORE : Slot.PERSONAL;
        }
    }

    // 인기 목록은 공용 색인 순서 그대로 사용한다. 안전 검사를 통과한 개인화 후보와 교집합만 허용한다.
    private final List<Ranked> personal;
    private final List<Ranked> popular;
    private final Stop unavailable;

    PersonalSelection(String catalog, List<Ranked> ranked, String popularityCatalog,
                      List<String> popularityOrder, boolean incomplete) {
        if (catalog == null || catalog.isBlank() || popularityCatalog == null || popularityCatalog.isBlank()
                || ranked == null || popularityOrder == null || !catalog.equals(popularityCatalog)) {
            unavailable = catalog != null && popularityCatalog != null && !catalog.equals(popularityCatalog)
                    ? Stop.RETRY : Stop.DATA_NOT_READY;
            personal = popular = List.of();
            return;
        }
        unavailable = incomplete ? Stop.DATA_NOT_READY : null;
        personal = List.copyOf(ranked);
        var byId = new HashMap<String, Ranked>();
        for (var r : ranked) byId.put(r.product().id(), r);
        popular = popularityOrder.stream().map(byId::get).filter(Objects::nonNull).toList();
    }

    static boolean exploration(long ordinal) {
        long position = ordinal % 10;
        return position == 4 || position == 7 || position == 0;
    }

    /** excluded는 전체 seen, 현재·Frozen·앞선 예약 및 새로 차단된 상품을 포함한다. */
    Result select(long ordinal, List<Category> history, Set<String> excluded) {
        if (ordinal < 1) throw new IllegalArgumentException("ordinal");
        var recent = history.subList(Math.max(0, history.size() - 9), history.size());
        if (recent.stream().anyMatch(c -> !c.complete())) return Stop.DATA_NOT_READY;
        boolean explore = exploration(ordinal);
        if (explore) {
            var pick = scan(popular, ordinal, recent, excluded, Reason.POPULAR_RANK);
            if (pick != null) return pick;
        }
        var pick = scan(personal, ordinal, recent, excluded,
                explore ? Reason.PERSONALIZED_FALLBACK : Reason.PERSONAL_RANK);
        if (pick != null) return pick;
        if (unavailable != null) return unavailable;
        return personal.stream().anyMatch(r -> !excluded.contains(r.product().id()))
                ? Stop.DATA_NOT_READY : Stop.EXHAUSTED;
    }

    // 각 상품의 최소 완화 단계를 구하면 단계별 전체 재탐색과 같은 순서로 한 번에 고를 수 있다.
    private static Pick scan(List<Ranked> source, long ordinal, List<Category> recent,
                             Set<String> excluded, Reason reason) {
        Pick best = null;
        for (var r : source) {
            var category = r.product().category();
            if (excluded.contains(r.product().id()) || !category.complete()) continue;
            int level = level(category, recent, reason == Reason.POPULAR_RANK);
            if (best == null || level < best.level()) best = new Pick(ordinal, r, reason, level);
            if (level == 0) break;
        }
        return best;
    }

    private static int level(Category c, List<Category> recent, boolean explore) {
        if (recent.isEmpty()) return 0;
        var last = recent.get(recent.size() - 1);
        if (last.subcategory().equals(c.subcategory())) return 4;
        int home = 0, sub = 0;
        for (var prev : recent) {
            if (prev.home().equals(c.home())) home++;
            if (prev.subcategory().equals(c.subcategory())) sub++;
        }
        if (sub >= 2) return 3;
        if (home >= 4) return 2;
        return explore && last.home().equals(c.home()) ? 1 : 0;
    }
}

package com.yorijori.preference.service;

import com.yorijori.preference.repository.ProfileRepository;
import com.yorijori.preference.repository.ProfileRepository.Row;
import com.yorijori.preference.service.IngredientMappings.Verdict;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 판정한 결과를 적용 기록에 남긴다. 등록과 추천판 전환이 같은 방법을 쓴다. */
@Component
@RequiredArgsConstructor
class IngredientSettlement {
    private final ProfileRepository profiles;
    private final IngredientMappings mappings;

    /** 이전 판 카드로 늦게 들어온 등록도 지금 적용판에 맞춘다. 사용자 행과 적용판 행을 잠근 뒤에 호출한다. */
    void settle(String user, long epoch) {
        var rows = profiles.constraints(user, epoch).stream().filter(Row::ingredient).toList();
        if (!rows.isEmpty()) save(rows, mappings.judge(rows, rows.get(0).release()));
    }

    void save(List<Row> rows, Map<String, Verdict> verdicts) {
        for (var row : rows) {
            var verdict = verdicts.get(row.key());
            if (!verdict.write()) continue;
            if (verdict.applied() == null) profiles.blockApplied(row.key(), verdict.reason());
            else profiles.saveApplied(row.key(), verdict.applied());
        }
    }
}

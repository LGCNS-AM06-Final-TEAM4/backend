package com.yorijori.common.event;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** 발행하기 전에 payload 규칙을 확인한다: 개인정보 금지(userId까지만), 시각은 UTC "Z". */
final class PayloadRules {

    // EVT-004(프로필 변경)도 nickname 없이 userId로 알리고, 받는 쪽이 API-ID-I01로 조회한다 (12/22 결정)
    private static final List<String> PERSONAL = List.of("email", "nickname", "phone", "contact");

    private PayloadRules() {
    }

    static void check(JsonNode node) {
        if (node.isArray()) {
            node.forEach(PayloadRules::check);
            return;
        }
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            String name = field.getKey();
            String normalized = name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
            if (PERSONAL.stream().anyMatch(normalized::contains)) {
                throw new InvalidEventException("payload에 개인정보 필드를 넣을 수 없음: " + name);
            }
            JsonNode value = field.getValue();
            if (name.endsWith("At") && value.isString() && !value.asString().endsWith("Z")) {
                throw new InvalidEventException("payload의 시각은 UTC(Z)여야 함: " + name);
            }
            check(value);
        }
    }
}

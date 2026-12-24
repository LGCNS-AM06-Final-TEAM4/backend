package com.yorijori.common.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class EventEnvelopeTest {

    @Test
    void 어느_오프셋으로_받아도_UTC로_바꿔_내보낸다() {
        Map<String, String> fields = EventTestSupport.fields("Sample", "e1", 3);
        fields.put("occurredAt", "2026-12-22T10:00:00.5+09:00");

        EventEnvelope event = EventEnvelope.from(fields);

        assertThat(event.toFields()).containsEntry("occurredAt", "2026-12-22T01:00:00.500Z")
                .containsEntry("aggregateRevision", "3");
        assertThat(EventEnvelope.from(event.toFields())).isEqualTo(event);
    }

    @ParameterizedTest
    @ValueSource(strings = {"eventId", "eventType", "aggregateType", "aggregateId", "aggregateRevision",
            "schemaVersion", "occurredAt", "payload"})
    void 봉투_필드가_하나라도_없으면_거절한다(String missing) {
        Map<String, String> fields = EventTestSupport.fields("Sample", "e1", 1);
        fields.remove(missing);

        assertThatThrownBy(() -> EventEnvelope.from(fields)).isInstanceOf(InvalidEventException.class)
                .hasMessageContaining(missing);
    }

    @ParameterizedTest
    @CsvSource({"aggregateRevision,1.5", "occurredAt,2026-12-22 10:00", "occurredAt,2026-12-22T10:00:00",
            "payload,[1]", "payload,{깨짐"})
    void 형식이_틀리면_거절한다(String field, String value) {
        Map<String, String> fields = EventTestSupport.fields("Sample", "e1", 1);
        fields.put(field, value);

        assertThatThrownBy(() -> EventEnvelope.from(fields)).isInstanceOf(InvalidEventException.class);
    }

    @Test
    void DB_컬럼보다_긴_값은_거절한다() {
        assertThatThrownBy(() -> EventTestSupport.fields("Sample", "e".repeat(65), 1))
                .isInstanceOf(InvalidEventException.class).hasMessageContaining("eventId");
    }

    @Test
    void 개인정보_필드와_UTC가_아닌_시각은_깊이와_상관없이_막는다() {
        for (Object payload : List.of(
                Map.of("nickname", "x"),
                Map.of("user", Map.of("Email", "x")),
                Map.of("items", List.of(Map.of("phone_number", "x"))),
                Map.of("changedAt", "2026-12-22T10:00:00+09:00"))) {
            assertThatThrownBy(() -> PayloadRules.check(JsonMapper.shared().valueToTree(payload)))
                    .isInstanceOf(InvalidEventException.class);
        }
        assertThatCode(() -> PayloadRules.check(JsonMapper.shared().valueToTree(
                Map.of("userId", "u1", "name", "두부", "changedAt", "2026-12-22T01:00:00Z")))).doesNotThrowAnyException();
    }
}

package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.*;

import com.yorijori.common.event.EventEnvelope;
import com.yorijori.common.event.InvalidEventException;
import com.yorijori.preference.dto.ProductChangedEvent;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JacksonException;

class ProductChangedEventTest {
    private static ProductChangedEvent parse(String schema, String products) {
        return ProductChangedEvent.from(EventEnvelope.from(Map.of("eventId", "00000000-0000-0000-0000-000000000001",
                "eventType", "ProductChanged", "aggregateType", "Catalog", "aggregateId", "raw",
                "aggregateRevision", "1", "schemaVersion", schema, "occurredAt", "2026-12-30T00:00:00Z", "payload",
                "{\"loadBatchId\":null,\"catalogVersion\":\"raw\",\"changedAt\":\"2026-12-30T00:00:00Z\",\"products\":"
                        + products + "}")));
    }

    /** Catalog의 ProductChangedEventPostgresTest가 고정한 발행 형식이다. */
    @Test
    void readsPublishedFormatAndKeepsOnlyTheLatestRevisionOfAProduct() {
        var event = parse("1", """
                [{"productId":"A","changeType":"CREATED","sourceRevision":1,"name":"달걀 10구","brand":"농장",
                  "department":"34-달걀","categoryId":"meat_egg","categoryLeaf":"달걀","imageUrl":"https://img/a.jpg",
                  "productUrl":"https://shop/a","unit":"1팩","price":10000,"discountPrice":8900,"soldOut":false,
                  "recommendable":true,"modeScope":"UNMAPPED","semanticId":"egg",
                  "allergenLabels":[{"allergenCode":"EGG","relationType":"CONTAINS","verificationStatus":"VERIFIED"}],
                  "reviewCount":12,"averageRating":4.50,"attributeIds":["11","12"]},
                 {"productId":"B","changeType":"DELETED","sourceRevision":3,"name":null},
                 {"productId":"B","changeType":"UPDATED","sourceRevision":2,"name":"두부"}]
                """);
        assertThat(event.catalogVersion()).isEqualTo("raw");
        assertThat(event.changed()).extracting(p -> p.get("productId").asString()).containsExactly("A");
        assertThat(event.deleted()).extracting(p -> p.get("sourceRevision").asLong()).containsExactly(3L);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[]", "{}", "[1]",
            "[{\"productId\":\"A\",\"changeType\":\"UPDATED\",\"sourceRevision\":1}]",
            "[{\"productId\":\"A\",\"changeType\":\"MOVED\",\"sourceRevision\":1,\"name\":\"n\"}]",
            "[{\"productId\":\"A\",\"changeType\":\"DELETED\",\"sourceRevision\":-1}]",
            "[{\"productId\":\"A\",\"changeType\":\"DELETED\",\"sourceRevision\":\"1\"}]",
            "[{\"productId\":\"A\",\"changeType\":\"UPDATED\",\"sourceRevision\":1,\"name\":\"n\",\"price\":-1}]",
            "[{\"productId\":\"A\",\"changeType\":\"UPDATED\",\"sourceRevision\":1,\"name\":\"n\",\"soldOut\":\"no\"}]"})
    void rejectsValuesThatCannotBeStored(String products) {
        assertThatThrownBy(() -> parse("1", products)).isInstanceOf(InvalidEventException.class);
    }

    @Test
    void rejectsUnknownSchemaAndDuplicateFields() {
        assertThatThrownBy(() -> parse("2", "[{\"productId\":\"A\",\"changeType\":\"DELETED\",\"sourceRevision\":1}]"))
                .isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> parse("1", "[{\"productId\":\"A\",\"productId\":\"B\",\"changeType\":\"DELETED\",\"sourceRevision\":1}]"))
                .isInstanceOf(JacksonException.class);
    }
}

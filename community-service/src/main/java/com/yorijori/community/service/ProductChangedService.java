package com.yorijori.community.service;

import com.yorijori.community.dto.ChangedProduct;
import com.yorijori.community.dto.EventEnvelope;
import com.yorijori.community.exception.InvalidEventException;
import com.yorijori.community.repository.InboxEventRepository;
import com.yorijori.community.repository.ProductSnapshotRepository;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** EVT-006 상품 변경을 product_snapshot에 반영한다. 이벤트 하나가 트랜잭션 하나다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductChangedService {

    static final String CONSUMER_NAME = "community-service.EVT-006";

    private final InboxEventRepository inboxEvents;
    private final ProductSnapshotRepository productSnapshots;
    private final JsonMapper jsonMapper;

    @Transactional
    public void apply(EventEnvelope event) {
        JsonNode payload = jsonMapper.readTree(event.payload());
        JsonNode products = payload.path("products");
        if (!products.isArray()) {
            throw new InvalidEventException("products가 배열이 아님");
        }
        if (!inboxEvents.saveIfNew(CONSUMER_NAME, "catalog-service", event)) {
            log.info("이미 처리한 상품 변경 이벤트 무시: eventId={}", event.eventId());
            return;
        }
        String catalogVersion = payload.path("catalogVersion").asString(null);
        OffsetDateTime changedAt = changedAt(payload);
        int applied = 0;
        for (JsonNode node : products) {
            ChangedProduct product = jsonMapper.treeToValue(node, ChangedProduct.class);
            if (product.changeType() == null) {
                throw new InvalidEventException("changeType 없음: productId=" + product.productId());
            }
            boolean saved = product.changeType() == ChangedProduct.ChangeType.DELETED
                    ? productSnapshots.markDeleted(product, catalogVersion, changedAt, node.toString())
                    : productSnapshots.save(product, catalogVersion, node.toString());
            applied += saved ? 1 : 0;
        }
        log.info("상품 변경 반영: eventId={}, 상품 {}건 중 {}건 반영", event.eventId(), products.size(), applied);
    }

    private static OffsetDateTime changedAt(JsonNode payload) {
        try {
            return OffsetDateTime.parse(payload.path("changedAt").asString(""));
        } catch (DateTimeException e) {
            throw new InvalidEventException("changedAt 형식 오류");
        }
    }
}

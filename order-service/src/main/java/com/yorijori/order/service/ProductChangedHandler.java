package com.yorijori.order.service;

import com.yorijori.order.dto.ProductChangedEvent;
import com.yorijori.order.repository.InboxRepository;
import com.yorijori.order.repository.ProductSnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;

/**
 * EVT-006 처리: catalog-service 상품 변경 이벤트를 orders__product_snapshot에 반영한다.
 * - 이벤트 1건 = 트랜잭션 1개. inbox 기록과 스냅샷 갱신이 함께 커밋된다
 * - CREATED/UPDATED: 같은 상품에서 이미 받은 source_revision 이하는 무시한다
 * - DELETED: deleted_at을 기록해 조회에서 제외한다 (구버전 이벤트로 되살아나지 않게 source_revision도 함께 기록)
 */
@Service
public class ProductChangedHandler {

    private static final Logger log = LoggerFactory.getLogger(ProductChangedHandler.class);

    static final String CONSUMER = "order-service.EVT-006";

    private final ProductSnapshotRepository snapshots;
    private final InboxRepository inbox;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    public ProductChangedHandler(ProductSnapshotRepository snapshots, InboxRepository inbox,
                                 TransactionTemplate tx, ObjectMapper json) {
        this.snapshots = snapshots;
        this.inbox = inbox;
        this.tx = tx;
        this.json = json;
    }

    public void handle(ProductChangedEvent event) {
        event.validate();
        OffsetDateTime changedAt = event.changedTime();
        String result = tx.execute(status -> {
            if (!inbox.markProcessed(CONSUMER, event.eventId(), "catalog-service",
                    event.aggregateId(), event.maxRevision())) {
                return "이미 처리한 이벤트 → 무시";
            }
            int applied = 0;
            int ignored = 0;
            for (ProductChangedEvent.Product p : event.products()) {
                String sourcePayload = json.writeValueAsString(p);
                boolean updated;
                if (ProductChangedEvent.DELETED.equals(p.changeType())) {
                    updated = snapshots.markDeleted(p, event.catalogVersion(), changedAt, sourcePayload);
                } else {
                    String allergenJson = p.allergenLabels() == null ? null : json.writeValueAsString(p.allergenLabels());
                    updated = snapshots.applyCatalogChange(p, event.catalogVersion(), allergenJson, sourcePayload);
                }
                if (updated) {
                    applied++;
                } else {
                    ignored++;
                }
            }
            return "반영 " + applied + "건, 구버전 무시 " + ignored + "건";
        });
        log.info("EVT-006 eventId={} catalogVersion={} products={}: {}",
                event.eventId(), event.catalogVersion(), event.products().size(), result);
    }
}

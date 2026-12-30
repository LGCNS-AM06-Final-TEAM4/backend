package com.yorijori.preference.service;

import com.yorijori.common.event.EventEnvelope;
import com.yorijori.preference.dto.ProductChangedEvent;
import com.yorijori.preference.repository.ProductChangeRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** EVT-006 상품 변경을 일반 상품 사본에 반영한다. 트랜잭션과 eventId 중복 확인은 common-event가 한다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductChangeService {
    public static final String CONSUMER_NAME = "preference-service.EVT-006";
    public static final String SOURCE_SERVICE = "catalog-service";

    private final ProductChangeRepository products;

    // 봉투의 aggregateRevision은 이벤트 발행 번호다. 순서는 상품마다 sourceRevision으로 가린다.
    public void apply(EventEnvelope envelope) {
        var event = ProductChangedEvent.from(envelope);
        var applied = products.apply(event);
        log.info("상품 변경 반영: eventId={}, 수신 {}건, 변경 {}건, 삭제 {}건, 같은 판 보충 {}건", envelope.eventId(),
                event.changed().size() + event.deleted().size(), applied.changed(), applied.deleted(),
                applied.supplemented());
    }
}

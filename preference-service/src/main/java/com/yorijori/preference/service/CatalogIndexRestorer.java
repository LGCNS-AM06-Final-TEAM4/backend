package com.yorijori.preference.service;

import com.yorijori.preference.domain.CatalogRelease;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import com.yorijori.preference.repository.CatalogReplicaRepository.Applied;
import com.yorijori.preference.repository.ProductChangeRepository;
import com.yorijori.preference.repository.ProductChangeRepository.Recommended;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.erdtman.jcs.JsonCanonicalizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 재시작 등으로 메모리 색인이 없을 때 DB에 적용된 추천판에서 되살린다.
 * 이벤트로 상품 판이 추천판보다 앞서면 같은 추천판을 다시 받아 적용할 수 없어, 다음 추천판까지 모든 공급이 멈춘다.
 * 앞선 상품은 {@link PopularHomeSupply}가 제외한다.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = {"events.product-changed.enabled", "preference.snapshot.enabled"}, havingValue = "true")
@RequiredArgsConstructor
class CatalogIndexRestorer {
    private final CatalogIndex index;
    private final CatalogReplicaRepository replicas;
    private final ProductChangeRepository products;
    private final JsonMapper json;
    @Value("${preference.home.approved-dictionary:}")
    private String dictionary;
    @Value("${preference.home.approved-safety-metadata:}")
    private String safety;
    private String rejected;

    @Scheduled(fixedDelayString = "${preference.snapshot.restore-interval-ms:10000}",
            initialDelayString = "${preference.snapshot.restore-initial-delay-ms:0}")
    void restore() {
        try {
            var before = index.current();
            var state = replicas.current().orElse(null);
            if (state == null || before != null && before.state().equals(state)) return;
            var rows = products.recommended(state.version());
            // 적용 당시의 원문 전체가 남아 있고 지금 승인한 사전판일 때만 쓴다. 아니면 추천판을 다시 받을 때까지 기다린다.
            if (!state.dictionary().equals(dictionary) || !verified(state, rows)) {
                if (!state.version().equals(rejected)) log.warn("Catalog recommendation cannot be restored from the applied copy");
                rejected = state.version();
                return;
            }
            Map<String, JsonNode> copies = new HashMap<>();
            rows.forEach(row -> copies.put(row.item().get("productId").asString(), row.copy()));
            var view = CatalogIndex.build(new CatalogRelease(state.version(), state.hash(), state.dictionary(),
                    state.ingredientRelease(), Map.of(), rows.stream().map(Recommended::item).toList()), copies);
            // 읽는 동안 새 추천판이 적용됐으면 덮어쓰지 않는다. 그래도 어긋나면 공급이 DB 적용판과 대조해 거부한다.
            if (index.current() == before && replicas.current().filter(state::equals).isPresent()) {
                index.publish(view);
                log.info("Catalog recommendation restored: {} products", rows.size());
            }
        } catch (IOException | RuntimeException failure) {
            log.warn("Catalog recommendation restore failed: {}", failure.getClass().getSimpleName());
        }
    }

    private boolean verified(Applied state, List<Recommended> rows) throws IOException {
        var items = rows.stream().map(Recommended::item).toList();
        return !items.isEmpty()
                && items.stream().allMatch(item -> safety.equals(item.path("safetyMetadataVersion").asString(null)))
                && state.hash().equals(CatalogVerifier.sha256(
                        new JsonCanonicalizer(json.writeValueAsString(items)).getEncodedUTF8()));
    }
}

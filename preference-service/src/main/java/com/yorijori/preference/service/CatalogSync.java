package com.yorijori.preference.service;

import static com.yorijori.preference.domain.CatalogRelease.*;
import com.yorijori.preference.client.CatalogReader;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import feign.FeignException;
import java.io.IOException;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Slf4j
@Component
@EnableScheduling
@ConditionalOnProperty(name="preference.snapshot.enabled",havingValue="true")
@RequiredArgsConstructor
public class CatalogSync {
    private final CatalogReader reader;
    private final CatalogVerifier verifier;
    private final CatalogReplicaRepository repository;
    private final CatalogIndex index;
    private final IngredientRemapService ingredients;
    private final JsonMapper json;

    @Scheduled(fixedDelayString="${preference.snapshot.interval-ms:60000}",
            initialDelayString="${preference.snapshot.initial-delay-ms:0}")
    public synchronized void refresh() {
        try {
            try {
                synchronize();
            } catch (FeignException.Conflict conflict) {
                if (!"SNAPSHOT_CURSOR_EXPIRED".equals(errorCode(conflict))) throw conflict;
                synchronize();
            }
        } catch (Exception failure) {
            // Feign 예외 메시지에는 전체 URL 및 응답 본문이 들어갈 수 있다.
            log.warn("Catalog recommendation unavailable: {}",failure instanceof FeignException f
                    ? "HTTP "+f.status() : failure instanceof ValidationFailure ? failure.getMessage()
                    : failure.getClass().getSimpleName());
        }
    }

    private <T> T readSnapshot(String version, Supplier<T> request) {
        try {
            return request.get();
        } catch (FeignException.Conflict conflict) {
            if (version!=null && "SNAPSHOT_REVOKED".equals(errorCode(conflict))) {
                var active=index.current();
                if (active!=null && version.equals(active.state().version())) index.publish(null);
                repository.revoke(version);
            }
            throw conflict;
        }
    }

    private String errorCode(FeignException.Conflict conflict) {
        return json.readTree(conflict.contentUTF8()).at("/error/code").asString("");
    }

    private void synchronize() throws IOException {
        var expected=repository.current();
        var active=index.current();
        boolean ready=active!=null && expected.filter(active.state()::equals).isPresent();
        if (!ready) index.publish(null);
        var first=ready ? readSnapshot(active.state().version(),
                ()->reader.first(active.state().version(),active.state().hash())) : reader.first(null,null);
        if (ready && unchanged(first,active.state().version(),active.state().hash())) return;
        var version=required(first,"catalogVersion");
        var release=verifier.verify(version,first.path("manifest"),readSnapshot(version,()->reader.items(first)));
        var copies=reader.copies();
        for (var item:release.items()) {
            var copy=copies.get(required(item,"productId"));
            check(copy!=null && !required(copy,"name").isBlank() && !required(copy,"catalogVersion").isBlank()
                    && copy.path("deletedAt").isNull() && required(copy,"sourceRevision").equals(required(item,"productVersion")),
                    "missing or stale copy");
            if (item.get("recommendable").asBoolean()) {
                check(copy.path("soldOut").isBoolean() && !copy.get("soldOut").asBoolean()
                        && copy.path("discountPrice").isIntegralNumber()
                        && copy.get("discountPrice").asLong()==item.at("/price/amount").asLong(),"sale evidence");
            }
        }
        var next=CatalogIndex.build(release,copies);
        var confirmed=readSnapshot(version,()->reader.first(version,release.hash()));
        check(unchanged(confirmed,version,release.hash()),"publication changed");
        var matching=release.items().stream().map(item->copies.get(item.get("productId").asString())).toList();
        // 대응표 자체가 잘못되면 전환하지 않는다. 사용자별 미해결은 전환을 막지 않는다.
        ingredients.verify(expected,release);
        var remapped=repository.apply(expected,release,matching,()->ingredients.remap(expected,release));
        index.publish(next);
        log.info("Ingredient constraints remapped: {}",remapped);
        log.info("Catalog recommendation applied: {} products, {} popular candidates",release.items().size(),next.popular().size());
    }

    private boolean unchanged(JsonNode page,String version,String hash) {
        return "UNCHANGED".equals(required(page,"status")) && version.equals(required(page,"catalogVersion"))
                && hash.equals(required(page,"manifestHash"));
    }
}

package com.yorijori.preference.service;

import com.yorijori.preference.domain.CatalogRelease;
import com.yorijori.preference.repository.CatalogReplicaRepository.Applied;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
public class CatalogIndex {
    record View(Applied state, Map<String,JsonNode> copies, Map<String,JsonNode> personal, List<JsonNode> popular,
                Map<String,List<JsonNode>> categories) {
        List<JsonNode> candidates(String category) {
            return category==null ? popular : categories.getOrDefault(category,List.of());
        }
    }

    private volatile View view;
    private final boolean enabled;

    public CatalogIndex(@Value("${preference.snapshot.enabled:false}") boolean enabled) {
        this.enabled=enabled;
    }

    View current() { return view; }
    void publish(View next) { view=next; }

    boolean allows(String version) {
        var active=view;
        return !enabled || active!=null && active.state().version().equals(version);
    }

    static View build(CatalogRelease release, Map<String,JsonNode> copies) {
        var personal = new HashMap<String,JsonNode>();
        var selectedCopies = new HashMap<String,JsonNode>();
        for (var item : release.items()) {
            if (!item.path("recommendable").asBoolean(false)
                    || !"ON_SALE".equals(item.path("saleStatus").asString(""))) continue;
            String id = item.get("productId").asString();
            personal.put(id, item);
            selectedCopies.put(id, copies.get(id));
        }
        var sorted=personal.values().stream()
                .filter(i->i.path("popularityScore").isNumber())
                .sorted(Comparator.comparingDouble((JsonNode i)->i.get("popularityScore").asDouble()).reversed()
                        .thenComparing(i->i.get("productId").asString(),CatalogVerifier::compareIds))
                .toList();
        Map<String,List<JsonNode>> categories=new HashMap<>();
        for (var item:sorted) {
            categories.computeIfAbsent(item.get("categoryId").asString(),key->new ArrayList<>()).add(item);
        }
        categories.replaceAll((key,value)->List.copyOf(value));
        return new View(new Applied(release.version(),release.hash(),release.dictionary(),release.ingredientRelease()),
                Map.copyOf(selectedCopies),Map.copyOf(personal),sorted,Map.copyOf(categories));
    }
}

package com.yorijori.preference.service;

import com.yorijori.preference.config.RankingProperties;
import com.yorijori.preference.repository.CombinationContextRepository;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.service.HomeSupply.Query;
import com.yorijori.preference.service.PersonalRanking.Category;
import com.yorijori.preference.service.PersonalRanking.Product;
import com.yorijori.preference.service.PersonalSelection.Pick;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@RequiredArgsConstructor
@EnableConfigurationProperties(RankingProperties.class)
class PersonalPlanner {
    private final HomeRepository home;
    private final CombinationContextRepository activity;
    private final SwipeService swipe;
    private final RankingProperties settings;
    private final JsonMapper json;

    // 빈 Optional은 준비 대기, 빈 계획은 실제 소진이다.
    Optional<Map<String,ObjectNode>> plan(Query q, CatalogIndex.View view, ProfileService.Safety safety,
                                          List<String> favorites) {
        if (q.list() || q.category()!=null || q.anchor()!=null || q.cursor()!=null || q.limit()<1) return Optional.empty();
        var state = home.state(q.user());
        if (!state.unlocked() || state.revision()!=q.revision() || state.epoch()!=q.epoch()
                || state.constraints()!=q.constraints()) return Optional.empty();
        var seen = new HashSet<String>();
        var categories = new HashMap<String,Category>();
        for (var row : home.seen(q.user(), q.epoch(), q.session())) {
            seen.add(row.product());
            if (row.home()!=null) categories.put(row.product(), new Category(row.home(), row.subcategory()));
        }
        // 앞에서 예약한 미노출 카드는 위치와 다양성만 가상 반영한다.
        for (var id : q.reserved()) {
            var item = view.personal().get(id);
            if (item == null || !item.hasNonNull("subcategoryId")) return Optional.empty();
            seen.add(id);
            categories.put(id, new Category(item.get("homeCategoryId").asString(), item.get("subcategoryId").asString()));
        }
        var recent = new ArrayList<Category>();
        for (var id : q.recentProducts()) {
            if (!categories.containsKey(id)) return Optional.empty();
            recent.add(categories.get(id));
        }

        String dictionary = view.state().dictionary();
        var signals = activity.signals(q.user(), q.epoch());
        if (signals.stream().anyMatch(s -> !dictionary.equals(s.dictionary()))) return Optional.empty();
        var engine = new PersonalRanking(new ContextActivity(signals, new HashSet<>(), json));
        var mapped = settings.mapped(dictionary, favorites);
        var products = new ArrayList<Product>();
        boolean incomplete = false;
        for (var entry : view.personal().entrySet()) {
            var id = entry.getKey();
            var item = entry.getValue();
            if (seen.contains(id) || safety.products().contains(id)) continue;
            if (!"COMPLETE".equals(item.path("safetyInfoStatus").asString(""))
                    || !safety.ingredients().isEmpty() && !"COMPLETE".equals(item.path("ingredientInfoStatus").asString(""))) {
                incomplete = true;
                continue;
            }
            if (swipe.eligible(id, dictionary, item, safety)) products.add(product(id, item, mapped));
        }
        var popularity = view.popular().stream().map(i -> i.get("productId").asString()).toList();
        var selection = new PersonalSelection(view.state().version(), engine.rank(products),
                view.state().version(), popularity, incomplete);
        Map<String,ObjectNode> plan = new LinkedHashMap<>();
        while (plan.size() < q.limit()) {
            var result = selection.select(q.personalPosition()+plan.size()+1, recent, plan.keySet());
            if (!(result instanceof Pick pick)) {
                if (plan.isEmpty() && result != PersonalSelection.Stop.EXHAUSTED) return Optional.empty();
                break;
            }
            var p = pick.candidate().product();
            recent.add(p.category());
            plan.put(p.id(), evidence(q, view, engine, pick, !mapped.isEmpty()));
        }
        return Optional.of(plan);
    }

    private Product product(String id, JsonNode item, Set<String> mapped) {
        var attrs = new ArrayList<String>();
        item.get("attributeIds").forEach(a -> attrs.add(a.asString()));
        attrs.sort(CatalogVerifier::compareIds);
        double onboarding = mapped.isEmpty() ? 0 : (double) attrs.stream().filter(mapped::contains).count()/mapped.size();
        var sub = item.path("subcategoryId");
        var category = new Category(item.get("homeCategoryId").asString(), sub.isString() ? sub.asString() : null);
        return new Product(id, category, attrs, item.path("departmentId").asString(null),
                item.path("productTypeId").asString(null), item.at("/price/amount").asLong(), onboarding);
    }

    static boolean validReason(JsonNode selection, JsonNode exposure) {
        String requested = selection.path("requestedType").asString("");
        String actual = selection.path("actualType").asString("");
        boolean explore = PersonalSelection.exploration(selection.path("ordinal").asLong(-1));
        if (!(explore ? "EXPLORE" : "PERSONAL").equals(requested)) return false;
        String reason = selection.path("selectionReason").asString("");
        if (explore) {
            if (!("EXPLORE".equals(actual) && "POPULAR_RANK".equals(reason)
                    || "PERSONAL".equals(actual) && "PERSONALIZED_FALLBACK".equals(reason))) return false;
        } else if (!"PERSONAL".equals(actual) || !"PERSONAL_RANK".equals(reason)) return false;
        if (!selection.hasNonNull("message")) return "NONE".equals(selection.path("reasonType").asString(""));
        if (explore || !"ATTRIBUTE".equals(selection.path("reasonType").asString(""))
                || selection.path("message").asString("").isBlank()
                || selection.path("templateVersion").asString("").isBlank()
                || !(selection.path("contribution").asDouble(0) > 0)) return false;
        for (var id : exposure.path("attributeIds")) if (id.equals(selection.path("attributeId"))) return true;
        return false;
    }

    private ObjectNode evidence(Query q, CatalogIndex.View view, PersonalRanking engine, Pick pick, boolean mapped) {
        var product = pick.candidate().product();
        var score = pick.candidate().score();
        String dictionary = view.state().dictionary();
        var out = json.createObjectNode().put("productId",product.id()).put("ordinal",pick.ordinal())
                .put("catalogVersion",view.state().version()).put("dictionaryVersion",dictionary)
                .put("authorityRevision",q.revision()).put("constraintVersion",q.constraints())
                .put("policyVersion","5.11").put("requestedType",pick.requested().name())
                .put("actualType",pick.actual().name()).put("selectionReason",pick.reason().name())
                .put("relaxationLevel",pick.level()).put("homeCategoryId",product.category().home())
                .put("subcategoryId",product.category().subcategory()).put("rankKey",score.rankKey())
                .put("score",score.total()).put("behavior",score.behavior()).put("onboarding",score.onboarding())
                .put("pricePenalty",score.pricePenalty()).put("modalSimilarity",score.modalSimilarity())
                .put("reasonType","NONE").putNull("message");
        if (mapped) out.put("mappingVersion",settings.mappingVersion());
        if (pick.reason()==PersonalSelection.Reason.PERSONAL_RANK) {
            engine.strongest(product).ifPresent(c -> {
                out.put("attributeId",c.attributeId()).put("contribution",c.value());
                var message = settings.message(dictionary,c.attributeId());
                if (message!=null) out.put("reasonType","ATTRIBUTE").put("message",message)
                        .put("templateVersion",settings.templateVersion());
            });
        }
        return out;
    }
}

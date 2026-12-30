package com.yorijori.preference.service;

import static com.yorijori.preference.exception.SwipeErrorCode.*;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.preference.client.CatalogReader;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import com.yorijori.preference.repository.ProfileRepository;
import com.yorijori.preference.repository.HomeRepository;
import java.nio.charset.StandardCharsets;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@ConditionalOnProperty(name="preference.snapshot.enabled",havingValue="true")
@RequiredArgsConstructor
class PopularHomeSupply implements HomeSupply {
    private static final int SELECT_ATTEMPTS=3;
    private final CatalogIndex index;
    private final CatalogReplicaRepository replicas;
    private final ProfileRepository profiles;
    private final ProfileService profile;
    private final SwipeService swipe;
    private final CatalogReader catalog;
    private final JsonMapper json;
    private final PersonalPlanner planner;
    private final HomeRepository home;

    @Override
    public void verifyCurrent(Batch batch) {
        if (!index.allows(batch.catalog()) || !replicas.lockCurrent(batch.catalog())) {
            throw new BusinessException(CARDS_NOT_READY);
        }
    }

    @Override
    public Optional<Batch> load(Query q) {
        var view=index.current();
        if (view==null || replicas.current().filter(view.state()::equals).isEmpty()) {
            return Optional.empty();
        }
        var user=profiles.find(q.user()).orElse(null);
        if (user==null || user.epoch()!=q.epoch() || user.constraintVersion()!=q.constraints()) return Optional.empty();
        var safety=profile.safety(user,profiles.constraints(q.user(),q.epoch()));
        if (!safety.ready()) return Optional.empty();

        long version=version(view,q);
        if (q.version()!=null && version!=q.version()) {
            throw new BusinessException(q.cursor()!=null ? CURSOR_INVALID : ANCHOR_UNAVAILABLE);
        }
        // 추천판을 적용한 뒤 바뀐 상품은 드물다. 먼저 고르고, 바뀐 상품이 섞였을 때만 전체를 찾아 빼고 다시 고른다.
        Map<String,Boolean> blocked=Map.of();
        for (int attempt=0;attempt<SELECT_ATTEMPTS;attempt++) {
            var found=select(q,view,version,safety,user.foods(),blocked);
            if (found.isEmpty()) return Optional.empty();
            var chosen=found.get();
            if (home.products(List.copyOf(chosen.items().keySet()),view.state().version()).size()==chosen.items().size()) {
                return display(view,version,chosen.items(),chosen.next(),chosen.plan());
            }
            blocked=home.blocked(view.personal());
        }
        return Optional.empty();
    }

    private record Selected(Map<String,JsonNode> items, String next, Map<String,ObjectNode> plan) {}

    // 빈 Optional은 준비 대기, 빈 선택은 실제 소진이다.
    private Optional<Selected> select(Query q, CatalogIndex.View view, long version, ProfileService.Safety safety,
                                      List<String> favorites, Map<String,Boolean> blocked) {
        if ("PERSONAL".equals(q.mode())) {
            return planner.plan(q,view,safety,favorites,blocked).map(plan -> {
                Map<String,JsonNode> items = new LinkedHashMap<>();
                plan.keySet().forEach(id -> items.put(id,view.personal().get(id)));
                return new Selected(items,null,plan);
            });
        }
        if (!"POPULAR".equals(q.mode())) return Optional.empty();
        var candidates=view.candidates(q.category());
        var excluded = new HashSet<>(q.reserved());
        if (q.continuation()) {
            home.seen(q.user(),q.epoch(),q.session()).forEach(row -> excluded.add(row.product()));
        }
        int start=offset(q,version,candidates.size());
        // 목록에서 기준 상품으로 돌아온 경우에도 해당 순위 뒤에서만 이어간다.
        if (q.afterProduct()!=null) {
            while (start<candidates.size() && !q.afterProduct().equals(candidates.get(start).get("productId").asString())) start++;
            if (start==candidates.size()) return Optional.empty();
            start++;
        }
        boolean anchored=q.anchor()==null;
        boolean incomplete=false;
        Map<String,JsonNode> selected=new LinkedHashMap<>();
        String next=null;
        for (int i=start;i<candidates.size();i++) {
            var item=candidates.get(i);
            String id=item.get("productId").asString();
            if (excluded.contains(id) || safety.products().contains(id)) continue;
            var recheck=blocked.get(id);
            if (recheck!=null) {
                incomplete|=recheck;
                continue;
            }
            if (!safety.verified(item)) {
                incomplete=true;
                continue;
            }
            if (!swipe.eligible(id,view.state().dictionary(),item,safety)) continue;
            if (!anchored && !id.equals(q.anchor())) continue;
            anchored=true;
            if (selected.size()==q.limit()) {
                next=cursor(q,version,i);
                break;
            }
            selected.put(id,item);
        }
        if (!anchored) throw new BusinessException(ANCHOR_UNAVAILABLE);
        if (selected.isEmpty() && incomplete) return Optional.empty();
        return Optional.of(new Selected(selected,next,Map.of()));
    }

    private Optional<Batch> display(CatalogIndex.View view, long version, Map<String,JsonNode> selected,
                                    String next, Map<String,ObjectNode> plan) {
        List<ObjectNode> cards=new ArrayList<>();
        if (!selected.isEmpty()) {
            try {
                var display=catalog.display(List.copyOf(selected.keySet()));
                for (String id:selected.keySet()) {
                    var card=card(selected.get(id),view.copies().get(id),display.get(id));
                    if (card==null) return Optional.empty();
                    var evidence = plan.get(id);
                    if (evidence!=null) {
                        card.put("requestedSlotType",evidence.get("requestedType").asString())
                                .put("slotType",evidence.get("actualType").asString())
                                .put("relaxationLevel",evidence.get("relaxationLevel").asInt())
                                .put("reasonAvailable",evidence.hasNonNull("message"));
                        card.set("selection",evidence);
                    }
                    cards.add(card);
                }
            } catch (RuntimeException unavailable) {
                return Optional.empty();
            }
        }
        if (view!=index.current() || replicas.current().filter(view.state()::equals).isEmpty()) return Optional.empty();
        return Optional.of(new Batch(version,view.state().version(),"5.11",cards,next,selected.isEmpty()));
    }

    // I06의 동일 수정판 판매가만 사용한다. 표시 근거 누락 시 순서를 건너뛰지 않는다.
    private ObjectNode card(JsonNode item, JsonNode copy, JsonNode display) {
        if (!"ON_SALE".equals(display.path("saleStatus").asString(""))
                || !copy.get("sourceRevision").asString().equals(display.path("productVersion").asString(""))
                || !"KRW".equals(display.at("/price/currency").asString(""))
                || display.path("imageUrl").asString("").isBlank() || display.path("imageVersion").asString("").isBlank()
                || display.path("name").asString("").isBlank() || !copy.path("reviewCount").isIntegralNumber()) return null;
        var amount=display.at("/price/amount");
        var sale=copy.get("discountPrice");
        if (!amount.isIntegralNumber() || sale==null || !sale.isIntegralNumber() || amount.asLong()!=sale.asLong()) return null;
        var card=json.createObjectNode().put("productId",copy.get("productId").asString())
                .put("name",display.get("name").asString()).put("soldOut",false)
                .put("requestedSlotType","POPULAR").put("slotType","POPULAR")
                .put("relaxationLevel",0).put("reasonAvailable",false);
        for (String field:List.of("brand","price","discountPrice","discountRate","rating","reviewCount")) {
            card.set(field,copy.get(field));
        }
        if (!copy.hasNonNull("price")) {
            card.set("price",amount);
            card.putNull("discountPrice").putNull("discountRate");
        }
        card.putArray("imageUrls").add(display.get("imageUrl"));
        var ingredients=card.putArray("ingredients");
        // I03은 표시명만 제공한다. 검증한 추천판 밖의 재료를 피드백 대상으로 만들지 않는다.
        if ("COMPLETE".equals(item.path("ingredientInfoStatus").asString(""))
                && copy.path("ingredients").isArray()) {
            Set<String> verified=new HashSet<>();
            item.path("ingredientIds").forEach(id->verified.add(id.asString()));
            for (var ingredient:copy.get("ingredients")) {
                if (verified.contains(ingredient.path("semanticId").asString(""))) ingredients.add(ingredient);
            }
        }
        return card;
    }

    private long version(CatalogIndex.View view,Query q) {
        List<Object> fields = new ArrayList<>(List.of(view.state().version(),view.state().hash(),
                q.user(),q.session(),q.epoch(),q.generation(),q.constraints(),Objects.toString(q.category(),"ALL")));
        if ("PERSONAL".equals(q.mode())) fields.addAll(List.of(q.mode(),q.revision(),q.personalPosition()));
        String fingerprint=json.writeValueAsString(fields);
        return Long.parseLong(CatalogVerifier.sha256(fingerprint.getBytes(StandardCharsets.UTF_8)).substring(0,13),16);
    }

    private String cursor(Query q,long version,int position) {
        String key=json.writeValueAsString(List.of(q.session(),version,position));
        return position+"."+CatalogVerifier.sha256(key.getBytes(StandardCharsets.UTF_8));
    }

    private int offset(Query q,long version,int size) {
        if (q.cursor()==null) return 0;
        String[] parts=q.cursor().split("[.]",-1);
        if (parts.length==2 && parts[0].matches("[1-9][0-9]{0,8}")) {
            int n=Integer.parseInt(parts[0]);
            if (n<size && q.cursor().equals(cursor(q,version,n))) return n;
        }
        throw new BusinessException(CURSOR_INVALID);
    }
}

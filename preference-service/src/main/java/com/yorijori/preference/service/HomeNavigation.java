package com.yorijori.preference.service;

import static com.yorijori.preference.exception.SwipeErrorCode.*;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.dto.HomeCommand.*;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.repository.HomeRepository.State;
import com.yorijori.preference.repository.ProfileRepository;
import com.yorijori.preference.repository.SwipeRepository;
import com.yorijori.preference.repository.SwipeRepository.Session;
import com.yorijori.preference.repository.SwipeRepository.Slot;
import com.yorijori.preference.service.HomeSupply.Batch;
import com.yorijori.preference.service.HomeSupply.Query;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@RequiredArgsConstructor
class HomeNavigation {
    private final HomeRepository home;
    private final RecommendationQueue recommendations;
    private final ActivityService activity;
    private final SwipeRepository swipes;
    private final SwipeService swipe;
    private final ProfileRepository profiles;
    private final ProfileService profile;
    private final Optional<HomeSupply> supply;
    private final JsonMapper json;
    @Value("${preference.snapshot.enabled:false}")
    private boolean snapshotEnabled;

    private Session current(State u, String id, String epoch, String generation) {
        if (Long.parseLong(epoch) != u.epoch()) throw new BusinessException(STALE_EPOCH);
        return swipes.active(u.user()).filter(s -> s.id().equals(id) && s.generation() == Long.parseLong(generation))
                .orElseThrow(() -> new BusinessException(STALE_SCOPE));
    }

    ProfileService.Safety safety(State u) {
        var p = profiles.find(u.user()).orElseThrow(() -> new BusinessException(CARDS_NOT_READY));
        var result = profile.safety(p,profiles.constraints(u.user(),u.epoch()));
        if (!result.ready()) throw new BusinessException(CARDS_NOT_READY);
        return result;
    }

    /** 재료 제약을 확인하지 못한 사용자에게는 저장된 카드와 소진 상태도 돌려주지 않는다. */
    void requireIngredients(State u) {
        var p = profiles.find(u.user()).orElseThrow(() -> new BusinessException(CARDS_NOT_READY));
        if (!profile.safety(p,profiles.constraints(u.user(),u.epoch())).ingredientReady()) {
            throw new BusinessException(CARDS_NOT_READY);
        }
    }

    void impress(State u, Impression c) {
        var s = current(u,c.sessionId(),c.epoch(),c.scopeGeneration());
        var nav = s.nav();
        var slot = swipes.slot(s,nav.path("currentSlotNo").asInt(-1))
                .orElseThrow(() -> new BusinessException(STALE_EXPOSURE));
        var ctx = slot.context();
        if (!swipe.assigned(s,slot,"CURRENT") || !c.cardToken().equals(ctx.path("cardToken").asString(""))
                || "LIST".equals(nav.path("view").asString("")) || home.hasStaged(u))
            throw new BusinessException(STALE_EXPOSURE);
        if (slot.exposed() && "EXPOSED".equals(slot.state()) && ctx.hasNonNull("countedExposureId")) return;
        if (slot.exposed() || !"FROZEN".equals(slot.state()) || !"READY".equals(ctx.path("gateEvidence").asString(""))
                || !swipe.safe(slot,safety(u))) throw new BusinessException(STALE_EXPOSURE);
        var evidence = (ObjectNode) swipes.exposureEvidence(slot.product(),slot.catalog())
                .orElseThrow(() -> new BusinessException(STALE_EXPOSURE));
        ctx.set("firstExposure", evidence);
        ctx.put("countedExposureId",uuid()).put("clientVisibleAt",c.clientVisibleAt());
        if ("PERSONAL".equals(s.mode()) && "ALL".equals(s.scope())) {
            long position = nav.path("personalPosition").asLong(0)+1;
            var selection = ctx.path("selection");
            if (snapshotEnabled || !selection.isMissingNode()) {
                if (position != selection.path("ordinal").asLong(-1)
                        || !consistent(ctx,evidence,selection,slot.product(),slot.catalog())
                        || !slot.item().path("homeCategoryId").equals(selection.path("homeCategoryId"))
                        || !slot.item().path("subcategoryId").equals(selection.path("subcategoryId")))
                    throw new BusinessException(STALE_EXPOSURE);
                evidence.put("snapshotVersion",ctx.path("snapshotVersion").asString(Long.toString(s.snapshot()))).set("selection",selection);
            }
            nav.put("personalPosition",position);
            ctx.put("logicalPosition",position);
            var recent = nav.withArray("recentProducts");
            recent.add(slot.product());
            while (recent.size()>9) recent.remove(0);
        }
        home.expose(s,slot);
        // 노출로 예약/실제 이력이 바뀌면 진행 중인 계획이 폐기될 수 있다.
        if (nav.path("refreshTail").asBoolean(false)
                || (!nav.hasNonNull("nextSlotNo") && !nav.path("tailExhausted").asBoolean(false))) {
            recommendations.request(s.user());
        }
    }

    /** 선정 근거가 배정한 카드, 상품, 추천판과 맞는지 본다. 노출을 수락할 때와 추천 이유를 조회할 때 함께 쓴다. */
    static boolean consistent(JsonNode ctx, JsonNode evidence, JsonNode selection, String product, String catalog) {
        return product.equals(selection.path("productId").asString(""))
                && catalog.equals(selection.path("catalogVersion").asString(""))
                && evidence.path("dictionaryVersion").equals(selection.path("dictionaryVersion"))
                && ctx.path("actualType").equals(selection.path("actualType"))
                && ctx.at("/card/requestedSlotType").equals(selection.path("requestedType"))
                && ctx.at("/card/relaxationLevel").asInt(-1) == selection.path("relaxationLevel").asInt(-2)
                && ctx.at("/card/reasonAvailable").asBoolean(false) == selection.hasNonNull("message")
                && PersonalPlanner.validReason(selection, evidence)
                && ctx.path("policyVersion").equals(selection.path("policyVersion"));
    }

    Query productsQuery(State u, Products q) {
        var s = current(u,q.sessionId(),q.epoch(),q.scopeGeneration());
        if (!"POPULAR".equals(s.mode())) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        if (!s.scope().equals(q.categoryId()==null ? "ALL" : q.categoryId())) throw new BusinessException(STALE_SCOPE);
        if (s.snapshot()!=Long.parseLong(q.snapshotVersion()))
            throw new BusinessException(q.cursor()!=null ? CURSOR_INVALID : ANCHOR_UNAVAILABLE);
        int limit = q.size()==null ? 20 : q.size();
        return new Query(s.user(),s.id(),s.epoch(),s.generation(),s.revision(),u.constraints(),
                s.mode(),q.categoryId(),s.snapshot(),q.anchorProductId(),q.cursor(),limit,0,List.of(),true);
    }

    JsonNode products(State u, Products q, Query expected, Batch supplied) {
        var batch = validate(u,productsQuery(u,q),expected,supplied);
        var out = json.createObjectNode().put("snapshotVersion",q.snapshotVersion()).put("anchorFallback",false)
                .put("nextCursor",batch.nextCursor()).put("hasNext",batch.nextCursor()!=null);
        var items = out.putArray("items");
        for (var card : batch.cards()) {
            var item = items.addObject();
            for (String key : List.of("productId","name","price","discountPrice","discountRate","rating","reviewCount","soldOut"))
                item.set(key,card.get(key));
            item.set("imageUrl",card.has("imageUrl") ? card.get("imageUrl") : card.path("imageUrls").get(0));
        }
        return out;
    }

    Batch fetch(Query q) {
        return supply.flatMap(provider -> provider.load(q)).orElseThrow(() -> new BusinessException(CARDS_NOT_READY));
    }

    Batch validate(State u, Query q, Query expected, Batch b) {
        if (!q.equals(expected)) throw new BusinessException(STALE_REVISION);
        supply.orElseThrow().verifyCurrent(b);
        var safety = safety(u);
        if (q.version()!=null && b.version()!=q.version())
            throw new BusinessException(q.cursor()!=null ? CURSOR_INVALID : ANCHOR_UNAVAILABLE);
        if (b.cards()==null || b.version()<0 || b.catalog()==null || b.policy()==null || b.policy().isBlank()
                || b.cards().size()>q.limit() || b.cards().isEmpty()!=b.exhausted()
                || b.exhausted() && b.nextCursor()!=null) throw new BusinessException(CARDS_NOT_READY);
        var ids = b.cards().stream().map(c -> c.path("productId").asString("")).toList();
        // I06 호출 중 이전 인기순 카드의 최초 표시가 수락되면 개인화 순번은 그대로일 수 있다.
        if (ids.stream().distinct().count()!=ids.size() || ids.stream().anyMatch(q.reserved()::contains))
            throw new BusinessException(CARDS_NOT_READY);
        if (("PERSONAL".equals(q.mode()) || q.continuation()) && !ids.isEmpty() && home.seen(q.user(),q.epoch(),q.session())
                .stream().anyMatch(row -> ids.contains(row.product()))) throw new BusinessException(STALE_REVISION);
        if (q.anchor()!=null && (ids.isEmpty() || !q.anchor().equals(ids.get(0))))
            throw new BusinessException(ANCHOR_UNAVAILABLE);
        if (!ids.isEmpty()) {
            var products = home.products(ids,b.catalog());
            if (products.size()!=ids.size() || products.stream().anyMatch(p ->
                    !swipe.safeProduct(p.id(),p.dictionary(),p.item(),safety))) throw new BusinessException(CARDS_NOT_READY);
            for (var card : b.cards()) {
                if (!displayReady(card,q.list())) throw new BusinessException(CARDS_NOT_READY);
            }
        }
        return b;
    }

    boolean displayReady(JsonNode card, boolean list) {
        boolean image = !card.path("imageUrl").asString("").isBlank()
                || !card.at("/imageUrls/0").asString("").isBlank() || card.path("noImageApproved").asBoolean(false);
        if (card.path("name").asString("").isBlank() || !card.path("price").isNumber()
                || card.path("soldOut").asBoolean(true) || !image || !card.path("reviewCount").isIntegralNumber()
                || !card.has("rating")) return false;
        return list || card.path("ingredients").isArray() && card.path("imageUrls").isArray()
                && card.hasNonNull("requestedSlotType") && card.hasNonNull("slotType")
                && card.path("relaxationLevel").asInt(-1)>=0 && card.path("relaxationLevel").asInt(-1)<=4;
    }

    record ScopePlan(Session old, boolean changed, boolean staged, Query query) {}

    ScopePlan plan(State u, Scope c, String sessionId) {
        boolean create = c.sessionId()==null;
        boolean restart = Boolean.TRUE.equals(c.restart());
        Session old = create ? null : current(u,c.sessionId(),c.epoch(),c.scopeGeneration());
        if (!create && u.revision()!=Long.parseLong(c.expectedAuthorityRevision()))
            throw new BusinessException(STALE_REVISION);
        boolean changed = !create && (!old.mode().equals(c.mode()) || !old.scope().equals(c.key()));
        boolean staged = home.hasStaged(u);
        if (staged && (create || changed || restart || c.list() || c.anchorProductId()!=null))
            throw new BusinessException(SAFETY_ADVANCE_REQUIRED);
        if ("PERSONAL".equals(c.mode()) && !u.unlocked()) throw new BusinessException(PERSONAL_LOCKED);
        var nav = create ? json.createObjectNode() : old.nav();
        if (c.anchorProductId()!=null && (changed || old.snapshot()!=Long.parseLong(c.snapshotVersion())))
            throw new BusinessException(ANCHOR_UNAVAILABLE);
        if (!create && !changed && "LIST".equals(nav.path("view").asString("")) && !c.list()
                && !restart && c.anchorProductId()==null) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        String id = create ? sessionId : old.id();
        long generation = u.generation()+(create || changed ? 1 : 0);
        boolean anchored = c.anchorProductId()!=null;
        boolean currentAnchor = anchored && sameAnchor(old,c.anchorProductId());
        // 현재 카드로 돌아갈 때는 공급을 거치지 않으므로, 다른 기준 상품과 같은 오류를 여기서 구분한다.
        if (currentAnchor && blocked(u,old)) throw new BusinessException(ANCHOR_UNAVAILABLE);
        boolean newBatch = create || changed || restart || anchored && !currentAnchor;
        // 접수 중인 안전 제외의 원본 카드는 이미 부적격이므로 교체하지 않고 PREF-027로 완료한다.
        // 접수가 남아 있어도 현재 카드가 없으면 지킬 원본이 없으므로 무효가 된 소진을 다시 확인한다.
        boolean source = staged && nav.path("currentSlotNo").asInt(-1)>=0;
        boolean recover = !newBatch && !anchored && !source && Boolean.TRUE.equals(c.takeover()) && blocked(u,old);
        Query query = null;
        if (newBatch || recover) {
            List<String> recent = new ArrayList<>();
            nav.path("recentProducts").forEach(item -> recent.add(item.asString()));
            query = new Query(u.user(),id,u.epoch(),generation,u.revision(),u.constraints(),c.mode(),
                    c.categoryId(),c.snapshotVersion()==null ? null : Long.valueOf(c.snapshotVersion()),
                    c.anchorProductId(),null,2,nav.path("personalPosition").asLong(0),recent,false,
                    List.of(),recover,null);
        }
        return new ScopePlan(old,changed,staged,query);
    }

    Session switchScope(State u, Scope c, ScopePlan plan, Query expected, Batch supplied) {
        var old = plan.old();
        boolean create = old==null;
        boolean changed = plan.changed();
        boolean takeover = Boolean.TRUE.equals(c.takeover());
        boolean newBatch = plan.query()!=null;
        if (newBatch != (expected!=null)) throw new BusinessException(STALE_REVISION);
        Batch batch = newBatch ? validate(u,plan.query(),expected,supplied) : null;
        String id = create ? expected.session() : old.id();
        long generation = newBatch ? expected.generation() : old.generation();
        var nav = create ? json.createObjectNode() : old.nav();
        if (create || takeover) {
            nav.put("writerId",uuid());
            nav.remove("guideToken");
        }
        nav.put("view",c.list() ? "LIST" : "CARD");
        nav.remove("safetyActionId");
        nav.remove("confirmedActionId");
        if (plan.staged()) {
            var action = swipes.action(old,"STAGED_SAFETY").orElseThrow();
            if (!old.id().equals(action.session())) throw new BusinessException(SAFETY_ADVANCE_REQUIRED);
            nav.put("safetyActionId",action.id());
        }
        // 공급 검증이 실패하거나 실제 소진된 경우 기존 Pending을 확정하지 않는다.
        var pending = changed && !batch.exhausted() ? swipes.action(old,"PENDING")
                .filter(a -> old.id().equals(a.session())).orElse(null) : null;
        long likes = u.likes();
        if (pending!=null) {
            swipes.confirm(pending);
            nav.put("confirmedActionId",pending.id());
            if ("LIKE".equals(pending.type())) likes++;
        }
        boolean unlocked = u.unlocked() || likes>=10;
        if (!u.unlocked() && unlocked) home.unlockGuides(u.user());
        Session s = new Session(u.user(),id,u.epoch(),generation,u.revision()+1,newBatch ? batch.version() : old.snapshot(),
                c.key(),c.mode(),nav,likes,unlocked,u.modalPending());
        home.open(s,create);
        if (newBatch) assign(u,s,batch);
        else if (takeover) rotate(s);
        home.finish(s,c.commandId(),pending!=null);
        if (pending != null) {
            activity.refresh(u.user());
            if ("PERSONAL".equals(s.mode())) s.nav().put("refreshTail",true);
        }
        return s;
    }

    /**
     * 상품, 추천판, 안전 제약이 바뀌어 기다려도 다시 표시할 수 없는 현재 위치인지 본다. 소진 상태면 소진 근거가 무효인지 본다.
     * 추천 색인이나 슬롯이 준비 중인 상태는 여기에 넣지 않는다. 그 경우는 503으로 재시도한다.
     */
    private boolean blocked(State u, Session s) {
        int no = s.nav().path("currentSlotNo").asInt(-1);
        if (no<0) return s.nav().path("exhausted").asBoolean(false) && !home.validExhaustion(s,u.constraints());
        var slot = swipes.slot(s,no).orElse(null);
        if (slot==null) return false;
        return "INVALIDATED".equals(slot.state()) || "CANCELLED".equals(slot.state()) || !slot.eligible()
                || !swipe.eligible(slot.product(),slot.dictionary(),slot.item(),safety(u));
    }

    private boolean sameAnchor(Session s, String anchor) {
        return swipes.slot(s,s.nav().path("currentSlotNo").asInt(-1))
                .filter(slot -> slot.product().equals(anchor)).isPresent();
    }

    private void rotate(Session s) {
        int no = s.nav().path("currentSlotNo").asInt(-1);
        for (int i=0; i<=HomeCards.WINDOW && no>=0; i++) {
            var slot = swipes.slot(s,no).orElse(null);
            if (slot==null && i>0) break;
            if (slot==null) throw new BusinessException(CARDS_NOT_READY);
            slot.context().put("after",uuid()).put("writerId",s.nav().path("writerId").asString()).put("cardToken",uuid());
            swipes.saveSlot(s,slot,slot.state());
            no = i==0 ? s.nav().path("nextSlotNo").asInt(-1) : slot.context().path("nextSlotNo").asInt(-1);
        }
    }

    void assign(State u, Session s, Batch batch) {
        var nav = s.nav();
        if (nav.hasNonNull("snapshotId")) home.cancelReady(s.id());
        nav.remove("refreshTail");
        nav.put("tailExhausted",false).put("exhausted",batch.exhausted()).putNull("nextCursor")
                .putNull("currentSlotNo").putNull("nextSlotNo").putNull("resumeSlotNo");
        String snapshot = uuid();
        nav.put("snapshotId",snapshot);
        home.publish(s,u.constraints(),snapshot,batch.catalog(),json.createObjectNode()
                .put("snapshotVersion",batch.version()).put("policyVersion",batch.policy()).put("exhausted",batch.exhausted()));
        if (batch.exhausted()) return;
        int first = home.firstFree(s.id());
        nav.put("currentSlotNo",first);
        if (batch.cards().size()>1) nav.put("nextSlotNo",first+1);
        append(s,batch,snapshot,first,0);
    }

    void append(Session s, Batch batch, String snapshot, int first, int protectedCount) {
        var nav = s.nav();
        for (int i=0; i<batch.cards().size(); i++) {
            var card = batch.cards().get(i);
            var ctx = json.createObjectNode().put("writerId",nav.path("writerId").asString())
                    .put("assignmentGeneration",s.generation())
                    .put("gateEvidence","READY").put("cardToken",uuid()).put("presentationKind","FIRST")
                    .put("actualType",card.path("slotType").asString()).put("policyVersion",batch.policy());
            if (card.has("selection")) {
                ctx.set("selection",card.get("selection"));
                card = card.deepCopy();
                card.remove("selection");
            }
            ctx.set("card",card);
            if (i+1<batch.cards().size()) ctx.put("nextSlotNo",first+i+1);
            int position = protectedCount + i;
            ctx.put("frozenRole",position==0 ? "CURRENT" : position==1 ? "NEXT" : "MUTABLE")
                    .put("after",uuid()).put("snapshotVersion",Long.toString(batch.version()));
            nav.put("nextCursor",ctx.get("after").asString());
            home.assign(s.id(),first+i,card.path("productId").asString(),snapshot,ctx);
        }
    }

    JsonNode response(State u, Session s, JsonNode claims) {
        requireIngredients(u);
        var nav = s.nav();
        if (nav.path("exhausted").asBoolean(false) && !home.validExhaustion(s,u.constraints()))
            throw new BusinessException(CARDS_NOT_READY);
        var out = json.createObjectNode().put("sessionId",s.id()).put("scopeGeneration",Long.toString(s.generation()))
                .put("epoch",Long.toString(s.epoch())).put("snapshotVersion",Long.toString(s.snapshot()))
                .put("mode",s.mode()).put("categoryId","ALL".equals(s.scope()) ? null : s.scope())
                .put("authorityRevision",Long.toString(s.revision())).put("nextCursor",nav.path("nextCursor").asString(null))
                .put("confirmedActionId",nav.path("confirmedActionId").asString(null))
                .put("pendingActionId",swipes.action(s,"PENDING").map(SwipeRepository.Action::id).orElse(null))
                .put("exhausted",nav.path("exhausted").asBoolean(false)).putNull("stagedSafety");
        out.set("guideClaims",claims);
        out.set("unlock",HomeService.progress(s.likes(),s.unlocked(),s.guideEligible())
                .put("unlockedNow",!u.unlocked() && s.unlocked()));
        var cards = out.putArray("cards");
        if (nav.hasNonNull("safetyActionId")) {
            out.putObject("stagedSafety").set("safetyActionId",nav.get("safetyActionId"));
            out.put("exhausted",false);
        } else if (!out.path("exhausted").asBoolean()) {
            var safety = safety(u);
            int no = nav.path("currentSlotNo").asInt(-1);
            for (int i=0; i<2 && no>=0; i++) {
                Slot slot = swipes.slot(s,no).orElse(null);
                if (slot==null || !swipe.assigned(s,slot,i==0 ? "CURRENT" : "NEXT")
                        || !("FROZEN".equals(slot.state()) || i==0 && "EXPOSED".equals(slot.state()))
                        || !"READY".equals(slot.context().path("gateEvidence").asString(""))
                        || !swipe.safe(slot,safety) || !(slot.context().get("card") instanceof ObjectNode card)) break;
                if (!displayReady(card,false)) {
                    if (i==0) throw new BusinessException(CARDS_NOT_READY);
                    break;
                }
                cards.add(cardDto(slot,card));
                out.put("nextCursor",slot.context().path("after").asString(null));
                no = i==0 ? nav.path("nextSlotNo").asInt(-1) : slot.context().path("nextSlotNo").asInt(-1);
            }
            if (cards.isEmpty()) throw new BusinessException(CARDS_NOT_READY);
        }
        return out;
    }

    ObjectNode cardDto(Slot slot, ObjectNode card) {
        var dto = json.createObjectNode();
        for (String field : List.of("name","brand","imageUrls","price","discountPrice","discountRate","rating",
                "reviewCount","soldOut","requestedSlotType","relaxationLevel","ingredients","reasonAvailable"))
            dto.set(field,card.get(field));
        dto.put("productId",slot.product()).put("wished",slot.wished())
                .put("cardToken",slot.context().path("cardToken").asString())
                .put("slotType",slot.context().path("actualType").asString())
                .put("presentationKind",slot.exposed() ? "RESUME" : "FIRST");
        return dto;
    }

    private static String uuid() { return UUID.randomUUID().toString(); }
}

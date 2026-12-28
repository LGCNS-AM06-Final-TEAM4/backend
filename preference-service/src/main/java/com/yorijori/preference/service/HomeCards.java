package com.yorijori.preference.service;

import static com.yorijori.preference.exception.SwipeErrorCode.*;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.preference.dto.HomeCommand.Cards;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.repository.HomeRepository.State;
import com.yorijori.preference.repository.SwipeRepository;
import com.yorijori.preference.repository.SwipeRepository.Session;
import com.yorijori.preference.repository.SwipeRepository.Slot;
import com.yorijori.preference.service.HomeSupply.Batch;
import com.yorijori.preference.service.HomeSupply.Query;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@RequiredArgsConstructor
class HomeCards {
    // 현재 및 다음 슬롯과 최대 두 페이지까지 선취한다.
    static final int WINDOW = 2 + 2 * Cards.MAX_SIZE;
    private final HomeRepository home;
    private final RecommendationQueue recommendations;
    private final SwipeRepository swipes;
    private final HomeNavigation navigation;
    private final SwipeService swipe;
    private final JsonMapper json;

    record Plan(Query query, String snapshot, int current, int last, String staged) {}
    record Page(Plan plan, JsonNode response) {}

    boolean finished(Session s, long constraints) {
        var nav = s.nav();
        if (nav.hasNonNull("nextSlotNo") || nav.path("refreshTail").asBoolean(false)
                || !home.validExhaustion(s,constraints)) return false;
        if (nav.path("exhausted").asBoolean(false)) return true;
        // 선취 끝과 실제 탐색 끝은 다르다. 마지막 카드의 표시 수락까지 기다린다.
        return nav.path("tailExhausted").asBoolean(false)
                && swipes.slot(s,nav.path("currentSlotNo").asInt(-1))
                .filter(slot -> swipe.assigned(s,slot,"CURRENT") && slot.exposed() && "EXPOSED".equals(slot.state()))
                .isPresent();
    }

    // 잠금 안에서는 현재 연결된 슬롯만 읽는다. 선취 커서는 해당 연결의 한 카드 바로 뒤를 가리킨다.
    Page read(State u, Cards request, boolean background) {
        var active = swipes.active(u.user());
        if (background && active.isEmpty()) return new Page(null,null);
        var s = active.orElseThrow(() -> new BusinessException(STALE_SCOPE));
        if (s.epoch()!=u.epoch() || !background && (!s.id().equals(request.sessionId())
                || s.generation()!=Long.parseLong(request.scopeGeneration()))) throw new BusinessException(STALE_SCOPE);
        var nav = s.nav();
        var staged = swipes.action(s,"STAGED_SAFETY").map(action -> {
            if (!s.id().equals(action.session())) throw new BusinessException(STALE_SCOPE);
            return action.id();
        }).orElse(null);
        boolean dirty = nav.path("refreshTail").asBoolean(false);
        boolean end = !dirty && (nav.path("tailExhausted").asBoolean(false) || nav.path("exhausted").asBoolean(false))
                && home.validExhaustion(s,u.constraints());
        int current = nav.path("currentSlotNo").asInt(-1);
        boolean waiting = false;
        int no = current;
        List<Slot> slots = new ArrayList<>();
        var safety = navigation.safety(u);
        while (no>=0 && slots.size()<WINDOW) {
            int i = slots.size();
            // 발행 계획은 두 보호 슬롯 뒤부터 다시 계산한다. 조회는 이전 판의 안전한 예약도 사용한다.
            if (background && dirty && i>=2) break;
            var slot = swipes.slot(s,no).orElseThrow(() -> new BusinessException(CARDS_NOT_READY));
            boolean source = i==0 && staged!=null;
            String role = i==0 ? "CURRENT" : i==1 ? "NEXT" : "MUTABLE";
            // 기존 세션은 전체 묶음을 NEXT로 저장했다. 보호 범위 밖은 재선정한다.
            if (i>=2 && swipe.assigned(s,slot,"NEXT")) {
                dirty = true;
                end = false;
                break;
            }
            // 이미 저장된 무효 연결도 복구한다. 준비 중인 직후 슬롯은 건너뛰지 않는다.
            if (!source && ("INVALIDATED".equals(slot.state()) || "CANCELLED".equals(slot.state()))) {
                end = false;
                break;
            }
            if (i>0 && "PREPARING".equals(slot.state())) {
                waiting = true;
                end = false;
                break;
            }
            if (!source && !swipe.safe(slot,safety)) {
                end = false;
                break;
            }
            if (i==1 && swipe.assigned(s,slot,"MUTABLE") && ready(slot,2)) {
                // PREPARING 동안 이동을 보류한 같은 슬롯만 복구한다.
                slot.context().put("frozenRole","NEXT");
                swipes.saveSlot(s,slot,"FROZEN");
                slot = swipes.slot(s,no).orElseThrow();
            }
            if (!swipe.assigned(s,slot,role)) throw new BusinessException(CARDS_NOT_READY);
            if (!slot.context().hasNonNull("after")) {
                slot.context().put("after",UUID.randomUUID().toString());
                swipes.saveSlot(s,slot,slot.state());
            }
            if (!source && !ready(slot,i)) {
                // 아직 준비 중인 슬롯 뒤를 먼저 노출하지 않는다.
                if (i==0) throw new BusinessException(CARDS_NOT_READY);
                waiting = true;
                end = false;
                break;
            }
            slots.add(slot);
            no = i==0 ? nav.path("nextSlotNo").asInt(-1) : slot.context().path("nextSlotNo").asInt(-1);
        }
        int start = background ? 0 : offset(slots,request.cursor());
        int limit = background ? 10 : request.limit();
        // 보호 범위 밖의 커서를 기준으로 새 판을 덧붙이면 예약 중복이 생긴다.
        boolean atTail = start==slots.size() && (!dirty || slots.size()<=2);
        boolean refill = !waiting && !end && (slots.size()<2 || (background ? dirty : atTail));
        Plan plan = refill && slots.size()<WINDOW ? plan(u,s,slots,staged,limit) : null;
        if (background) return new Page(plan,null);
        if (dirty && !waiting && plan==null) recommendations.request(u.user());
        var out = json.createObjectNode().put("sessionId",s.id()).put("epoch",Long.toString(s.epoch()))
                .put("scopeGeneration",Long.toString(s.generation())).put("snapshotVersion",Long.toString(s.snapshot()))
                .put("authorityRevision",Long.toString(s.revision())).putNull("nextCursor").putNull("stagedSafety")
                .put("pendingActionId",swipes.action(s,"PENDING").map(SwipeRepository.Action::id).orElse(null))
                .put("exhausted",end && start==slots.size());
        var cards = out.putArray("cards");
        if (staged!=null) {
            out.putObject("stagedSafety").put("safetyActionId",staged);
            out.put("exhausted",end && slots.size()==1);
        } else {
            for (int i=start; i<slots.size() && i<start+limit; i++) {
                var slot = slots.get(i);
                cards.add(navigation.cardDto(slot,(ObjectNode)slot.context().get("card")));
                out.put("nextCursor",slot.context().path("after").asString(null));
            }
            if (cards.isEmpty() && !end) return new Page(plan,null);
        }
        return new Page(plan,out);
    }

    private int offset(List<Slot> slots, String cursor) {
        if (cursor==null) return 0;
        for (int i=0; i<slots.size(); i++) {
            if (cursor.equals(slots.get(i).context().path("after").asString(null))) return i+1;
        }
        throw new BusinessException(CURSOR_INVALID);
    }

    private Plan plan(State u, Session s, List<Slot> slots, String staged, int limit) {
        var nav = s.nav();
        var reserved = slots.stream().filter(slot -> !slot.exposed()).map(Slot::product).toList();
        List<String> recent = new ArrayList<>();
        nav.path("recentProducts").forEach(id -> recent.add(id.asString()));
        long position = nav.path("personalPosition").asLong(0);
        if ("PERSONAL".equals(s.mode())) {
            recent.addAll(reserved);
            position += reserved.size();
        }
        var query = new Query(u.user(),s.id(),u.epoch(),s.generation(),u.revision(),u.constraints(),
                s.mode(),"ALL".equals(s.scope()) ? null : s.scope(),null,null,null,
                Math.min(limit,WINDOW-slots.size()),position,recent,false,reserved,true,
                slots.isEmpty() ? null : slots.get(slots.size()-1).product());
        return new Plan(query,nav.path("snapshotId").asString(null),nav.path("currentSlotNo").asInt(-1),
                slots.isEmpty() ? -1 : slots.get(slots.size()-1).no(),staged);
    }

    private boolean ready(Slot slot, int index) {
        boolean state = index>=2 ? "READY".equals(slot.state())
                : "FROZEN".equals(slot.state()) || index==0 && "EXPOSED".equals(slot.state());
        return state && "READY".equals(slot.context().path("gateEvidence").asString(""))
                && slot.context().get("card") instanceof ObjectNode card && navigation.displayReady(card,false);
    }

    void publish(State u, Cards request, Plan expected, Batch batch) {
        // 발행 직전에 사용자 판, 실제 노출, 예약열, 다른 인스턴스의 선행 발행까지 대조한다.
        var actual = read(u,request,request==null).plan();
        if (!expected.equals(actual)) throw new BusinessException(STALE_REVISION);
        navigation.validate(u,actual.query(),expected.query(),batch);
        Session s = swipes.active(u.user()).orElseThrow(() -> new BusinessException(STALE_SCOPE));
        var nav = s.nav();
        if (actual.last()<0) {
            navigation.assign(u,s,batch);
        } else {
            if (nav.path("refreshTail").asBoolean(false)) home.cancelReady(s.id());
            nav.remove("refreshTail");
            String snapshot = UUID.randomUUID().toString();
            home.publish(s,u.constraints(),snapshot,batch.catalog(),json.createObjectNode()
                    .put("snapshotVersion",batch.version()).put("policyVersion",batch.policy()).put("exhausted",batch.exhausted()));
            nav.put("snapshotId",snapshot).put("tailExhausted",batch.exhausted()).put("exhausted",false);
            int first = home.firstFree(s.id());
            var last = swipes.slot(s,actual.last()).orElseThrow();
            last.context().remove("nextSlotNo");
            if (!batch.exhausted()) last.context().put("nextSlotNo",first);
            swipes.saveSlot(s,last,last.state());
            boolean single = actual.current()==actual.last();
            if (single) {
                if (batch.exhausted()) nav.putNull("nextSlotNo");
                else nav.put("nextSlotNo",first);
            }
            navigation.append(s,batch,snapshot,first,single ? 1 : 2);
        }
        home.updateSnapshot(s,batch.version());
    }
}

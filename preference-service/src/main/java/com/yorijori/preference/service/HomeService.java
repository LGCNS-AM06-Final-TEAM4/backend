package com.yorijori.preference.service;

import static com.yorijori.preference.exception.SwipeErrorCode.*;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.config.RecommendationProperties;
import com.yorijori.preference.dto.HomeCommand;
import com.yorijori.preference.dto.HomeCommand.*;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.repository.HomeRepository.State;
import com.yorijori.preference.repository.OnboardingRepository;
import com.yorijori.preference.repository.SwipeRepository;
import com.yorijori.preference.repository.SwipeRepository.Session;
import com.yorijori.preference.service.RecommendationFailure.Kind;
import com.yorijori.preference.service.RecommendationFailure.Phase;
import com.yorijori.preference.service.RecommendationMetrics.Outcome;
import com.yorijori.preference.service.RecommendationMetrics.Trigger;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@Slf4j
@RequiredArgsConstructor
public class HomeService {
    private final RecommendationQueue recommendations;
    private final RecommendationProperties policy;
    private final RecommendationMetrics metrics;
    private final OnboardingService transactions;
    private final OnboardingRepository users;
    private final HomeRepository home;
    private final SwipeRepository swipes;
    private final HomeNavigation navigation;
    private final HomeCards cards;
    private final Optional<HomeCartCounts> cart;
    private final JsonMapper json;

    private <T> T locked(String user, Function<State,T> work) {
        return transactions.write(() -> {
            users.lockUser(user);
            if (users.withdrawn(user)) throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
            return work.apply(home.state(user));
        });
    }

    public JsonNode categories(String user) {
        if (users.withdrawn(user)) throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        var items = new ArrayList<HomeRepository.Category>();
        items.add(new HomeRepository.Category(null,"전체",0));
        items.addAll(home.categories());
        return json.createObjectNode().set("items",json.valueToTree(items));
    }

    public JsonNode unlock(String user) {
        return locked(user, u -> progress(u.likes(),u.unlocked(),u.modalPending()));
    }

    static ObjectNode progress(long likes, boolean unlocked, boolean eligible) {
        return tools.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("likeCount",likes).put("target",10).put("status",unlocked ? "UNLOCKED" : "LOCKED")
                .put("firstUnlockModalPending",unlocked && eligible);
    }

    public JsonNode summary(String user) {
        ZoneId zone = ZoneId.of("Asia/Seoul");
        var today = LocalDate.now(zone);
        var start = today.atStartOfDay(zone).toInstant();
        var result = locked(user, u -> {
            navigation.requireIngredients(u);
            var session = swipes.active(user).orElseThrow(() -> new BusinessException(CARDS_NOT_READY));
            // 안전 접수가 남아도 소진이 확인되면 탐색은 끝났다.
            if (!"PERSONAL".equals(session.mode())
                    || !cards.finished(session,u.constraints())) throw new BusinessException(CARDS_NOT_READY);
            return json.createObjectNode().put("date",today.toString())
                    .put("viewedCount",home.viewed(u,start,today.plusDays(1).atStartOfDay(zone).toInstant()))
                    .putNull("cartAddedCount").putNull("currentCartCount");
        });
        // 외부 응답을 기다리는 동안 사용자 잠금을 유지하지 않는다.
        try {
            cart.flatMap(c -> c.since(user,start)).ifPresent(counts -> {
                if (counts.addedCount()!=null && counts.addedCount()>=0) result.put("cartAddedCount",counts.addedCount());
                if (counts.currentCount()!=null && counts.currentCount()>=0) result.put("currentCartCount",counts.currentCount());
            });
        } catch (HomeCartCounts.Unavailable ignored) {
            // Order 지연은 확정된 홈 소진과 노출 수를 바꾸지 않는다.
        }
        return result;
    }

    /** 비동기 재계산 한 번. 항상 최신 상태를 읽고 시작하며, 실패하면 저장된 카드와 갱신 필요 상태를 그대로 둔다. */
    void refresh(String user) {
        HomeCards.Plan plan;
        try {
            plan = locked(user,u -> cards.read(u,null,true).plan());
        } catch (RuntimeException e) {
            var failure = new RecommendationFailure(RecommendationFailure.classify(Phase.READ,e),e);
            metrics.failed(Trigger.BACKGROUND,failure.kind());
            throw failure;
        }
        if (plan == null) return;
        Calculated result;
        try {
            result = calculate(Trigger.BACKGROUND,plan.query());
        } catch (RuntimeException e) {
            throw new RecommendationFailure(RecommendationFailure.classify(Phase.CALCULATE,e),e);
        }
        try {
            publish(Trigger.BACKGROUND,user,result,() -> locked(user,u -> {
                cards.publish(u,null,plan,result.batch());
                return null;
            }));
        } catch (RuntimeException e) {
            throw new RecommendationFailure(RecommendationFailure.classify(Phase.PUBLISH,e),e);
        }
    }

    private record Calculated(HomeSupply.Batch batch, String mode, long finished) {}

    // 후보 선정과 CAT-I06 표시 조회를 함께 잰다. 사용자 잠금 밖에서만 호출한다.
    private Calculated calculate(Trigger trigger, HomeSupply.Query query) {
        long start = System.nanoTime();
        var outcome = Outcome.FAILURE;
        try {
            var batch = navigation.fetch(query);
            long finished = System.nanoTime();
            // 조회 요청은 기다리는 사용자가 있으므로 제한하지 않는다. 비동기 계산은 늦은 결과를 발행하지 않는다.
            if (trigger==Trigger.BACKGROUND && finished-start>policy.budget().toNanos()) {
                outcome = Outcome.TIMEOUT;
                throw new RecommendationFailure(Kind.TIMEOUT,null);
            }
            outcome = Outcome.SUCCESS;
            return new Calculated(batch,query.mode(),finished);
        } catch (RuntimeException e) {
            metrics.failed(trigger,RecommendationFailure.classify(Phase.CALCULATE,e));
            throw e;
        } finally {
            long elapsed = System.nanoTime()-start;
            metrics.calculated(trigger,query.mode(),outcome,elapsed);
            if (elapsed>policy.warning().toNanos()) {
                log.warn("추천 계산 지연 trigger={} mode={} outcome={} elapsedMs={}",trigger,query.mode(),outcome,elapsed/1_000_000);
            }
        }
    }

    // work는 커밋까지 마치고 돌아온다. 그 뒤에 발행 시각을 기록한다.
    private <T> T publish(Trigger trigger, String user, Calculated calculated, Supplier<T> work) {
        Long confirmed = recommendations.confirmedAt(user);
        T result;
        try {
            result = work.get();
        } catch (RuntimeException e) {
            metrics.failed(trigger,RecommendationFailure.classify(Phase.PUBLISH,e));
            throw e;
        }
        metrics.published(trigger,calculated.mode(),System.nanoTime()-calculated.finished());
        recommendations.published(user,confirmed);
        return result;
    }

    public JsonNode cards(String user, Cards query) {
        query.validate();
        var page = locked(user,u -> cards.read(u,query,false));
        if (page.plan()!=null) {
            try {
                var result = calculate(Trigger.REQUEST,page.plan().query());
                return publish(Trigger.REQUEST,user,result,() -> locked(user,u -> {
                    cards.publish(u,query,page.plan(),result.batch());
                    return response(cards.read(u,query,false));
                }));
            } catch (BusinessException e) {
                if (e.getErrorCode()!=CARDS_NOT_READY && e.getErrorCode()!=STALE_REVISION) throw e;
                // 표시 지연이나 다른 발행과 경합하면 현재 유효한 카드만 다시 읽는다.
                return locked(user,u -> response(cards.read(u,query,false)));
            }
        }
        return response(page);
    }

    private JsonNode response(HomeCards.Page page) {
        if (page.response()==null) throw new BusinessException(CARDS_NOT_READY);
        return page.response();
    }

    public JsonNode products(String user, Products query) {
        var request = locked(user, u -> navigation.productsQuery(u,query));
        var batch = navigation.fetch(request);
        return locked(user, u -> navigation.products(u,query,request,batch));
    }

    private record Step(HomeSupply.Query request, JsonNode response) {}

    public JsonNode command(String user, String op, HomeCommand c) {
        String hash = OnboardingService.requestHash(List.of("HOME",op,c));
        var first = commandStep(user,op,c,hash,null,null);
        if (first.request()==null) return first.response();
        // Release both advisory locks before I06. Reclaim and check the receipt again on return.
        var result = calculate(Trigger.SCOPE,first.request());
        return publish(Trigger.SCOPE,user,result,
                () -> commandStep(user,op,c,hash,first.request(),result.batch())).response();
    }

    private Step commandStep(String user, String op, HomeCommand c, String hash,
                             HomeSupply.Query expected, HomeSupply.Batch batch) {
        return transactions.write(() -> {
            if (!swipes.claim(user,c.commandId())) throw new BusinessException(CommonErrorCode.COMMAND_IN_PROGRESS);
            users.lockUser(user);
            if (users.withdrawn(user)) throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
            State u = home.state(user);
            var receipt = swipes.receipt(user,c.commandId());
            if (receipt.isPresent()) {
                var saved = receipt.get();
                if (saved.epoch() != u.epoch()) throw new BusinessException(STALE_EPOCH);
                if (!hash.equals(saved.hash())) throw new BusinessException(CommonErrorCode.COMMAND_PAYLOAD_MISMATCH);
                // 재료판이 바뀐 뒤의 재전송이 확인하지 못한 카드를 되살리지 않게 한다.
                if (c instanceof Scope) navigation.requireIngredients(u);
                return new Step(null,saved.response().body());
            }
            JsonNode body = json.nullNode();
            if (c instanceof Scope scope) {
                var plan = navigation.plan(u,scope,expected==null ? UUID.randomUUID().toString() : expected.session());
                if (expected==null && plan.query()!=null) return new Step(plan.query(),null);
                Session s = navigation.switchScope(u,scope,plan,expected,batch);
                body = navigation.response(u,s,claim(s));
                home.navigate(s.id(),s.nav());
                if (s.nav().path("refreshTail").asBoolean(false)) recommendations.request(user);
            } else if (c instanceof Impression display) {
                navigation.impress(u,display);
            } else if (c instanceof Guide guide) {
                record(u,op,guide);
            } else throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
            home.receipt(u,c.commandId(),hash,op,body);
            return new Step(null,body);
        });
    }

    private JsonNode claim(Session s) {
        var claims = json.createArrayNode();
        if (s.nav().hasNonNull("safetyActionId") || s.nav().path("exhausted").asBoolean(false)) return claims;
        home.ensureGuide(s.user(),"HOME_INTRO");
        for (String code : List.of("HOME_INTRO","FIRST_UNLOCK_MODAL","TASTE_TAB_COACHMARK")) {
            if (!code.equals("HOME_INTRO") && !s.unlocked()) break;
            if (code.equals("TASTE_TAB_COACHMARK") && !s.mode().equals("PERSONAL")) break;
            var row = home.guide(s.user(),code).orElse(null);
            if (row == null || row.terminal() != null) continue;
            // 표시 후 권한이 사라진 안내는 재표시하거나 임의로 종료하지 않고 다음 안내를 확인한다.
            if (row.shown()) {
                if (s.nav().path("guideToken").asString("").equals(row.token())) break;
                continue;
            }
            if (row.token() != null) break;
            String token = UUID.randomUUID().toString();
            home.claim(s.user(),code,token);
            s.nav().put("guideToken",token);
            claims.addObject().put("guideCode",code).put("claimToken",token);
            break;
        }
        return claims;
    }

    private void record(State u, String code, Guide g) {
        if (g.action() == null || !switch (code) {
            case "HOME_INTRO" -> Set.of("SHOWN","COMPLETED","SKIPPED").contains(g.action());
            case "FIRST_UNLOCK_MODAL" -> Set.of("SHOWN","COMPLETED","LATER").contains(g.action());
            case "TASTE_TAB_COACHMARK" -> Set.of("SHOWN","COMPLETED").contains(g.action());
            default -> false;
        }) throw new BusinessException(INVALID_ACTION);
        if (!code.equals("HOME_INTRO") && !u.unlocked()) throw new BusinessException(NOT_UNLOCKED);
        var row = home.guide(u.user(),code).orElseThrow(() -> new BusinessException(STALE_CLAIM));
        if (!g.claimToken().equals(row.token())) throw new BusinessException(STALE_CLAIM);
        var s = swipes.active(u.user()).orElseThrow(() -> new BusinessException(STALE_CLAIM));
        if (!g.claimToken().equals(s.nav().path("guideToken").asString(""))) throw new BusinessException(STALE_CLAIM);
        if (row.terminal() != null && !row.terminal().equals(g.action())
                || !row.shown() && !"SHOWN".equals(g.action())) throw new BusinessException(GUIDE_STATE_CONFLICT);
        home.recordGuide(u.user(),g.claimToken(),g.action());
    }
}

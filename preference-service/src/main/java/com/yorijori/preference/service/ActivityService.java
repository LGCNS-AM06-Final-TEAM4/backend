package com.yorijori.preference.service;

import com.yorijori.preference.repository.ActivityRepository;
import com.yorijori.preference.repository.ActivityRepository.*;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import com.yorijori.preference.repository.CombinationContextRepository;
import com.yorijori.preference.repository.CombinationContextRepository.Signal;
import com.yorijori.preference.repository.ContributionRepository;
import com.yorijori.preference.repository.OnboardingRepository;
import com.yorijori.preference.service.RecommendationMetrics.Aggregation;
import com.yorijori.preference.service.RecommendationMetrics.Outcome;
import java.time.LocalDate;
import java.util.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@Slf4j
@RequiredArgsConstructor
public class ActivityService {
    private static final int CHECKPOINT_INTERVAL = 32;
    private final ActivityRepository store;
    private final ContributionRepository contributions;
    private final CombinationContextRepository context;
    private final OnboardingRepository users;
    private final CatalogReplicaRepository replicas;
    private final JsonMapper json;
    private final RecommendationQueue recommendations;
    private final RecommendationMetrics metrics;

    // 스와이프·홈·찜의 사용자 잠금과 쓰기 트랜잭션을 공유한다.
    void refresh(String user) {
        long start = System.nanoTime();
        var outcome = Outcome.FAILURE;
        try {
            var h = store.lock(user);
            var cp = store.checkpoint(h);
            boolean save = cp == null ? h.epoch() == 0 : h.change() - cp.change() >= CHECKPOINT_INTERVAL;
            var changed = save ? replay(h, cp) : Set.<LocalDate>of();
            project(h, save ? cp : null, changed, save);
            outcome = Outcome.SUCCESS;
        } finally {
            metrics.aggregated(Aggregation.REFRESH, outcome, System.nanoTime() - start);
        }
        // 확정 행동과 찜 변경만 집계를 갱신한다. 발행까지의 시간을 잴 시작점이다.
        recommendations.confirmed();
    }

    /** 장애 복구 진입점. 지연된 작업이 초기화 이후 세대를 덮어쓰지 못하게 한다. */
    @Transactional
    public void rebuild(String user, long expectedEpoch) {
        long start = System.nanoTime();
        // 커밋 시간까지 포함하고, 롤백되면 실패로 남긴다.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                metrics.aggregated(Aggregation.REBUILD, status == STATUS_COMMITTED ? Outcome.SUCCESS : Outcome.FAILURE,
                        System.nanoTime() - start);
            }
        });
        var h = store.lock(user);
        check(h.epoch() == expectedEpoch && !users.withdrawn(user));
        var cp = store.checkpoint(h);
        var changed = replay(h, cp);
        contributions.rebuild(user, expectedEpoch);
        project(h, cp, changed, true);
    }

    private Set<LocalDate> replay(Head h, Checkpoint cp) {
        check(h.fence() >= 0 && h.event() >= h.fence() && h.change() >= 0);
        if (cp == null) {
            check(h.epoch() == 0 && h.fence() == 0);
            cp = new Checkpoint(0,0,0,1,json.createObjectNode());
        }
        check(cp.version() == 1 && cp.revision() >= 0 && cp.revision() <= h.revision() && cp.change() >= 0
                && cp.change() <= h.change() && cp.event() >= h.fence() && cp.event() <= h.event());
        long change = cp.change(), revision = cp.revision(), event = cp.event();
        var changed = new HashSet<LocalDate>();
        var actions = store.actions(h, event);
        for (var a : actions) {
            event++;
            check(a.ord() == event);
            changed.add(a.date());
        }
        check(event == h.event());

        int index = 0, legacySlots = 0;
        for (var j : store.changes(h, change)) {
            change++;
            check(j.ord() == change && j.revision() > revision && j.revision() <= h.revision());
            revision = j.revision();
            switch (j.type()) {
                case "WISH_ADD", "WISH_REMOVE", "WISH_BATCH_REMOVE" -> {
                    check(j.validWishes());
                    if (j.dates() != null) {
                        for (var date : json.readTree(j.dates())) changed.add(LocalDate.parse(date.asString()));
                    }
                }
                case "SCOPE", "SWIPE", "FEEDBACK", "ADVANCE", "UNDO" -> {
                    // 영수증도 없는 구형 SCOPE 하나가 확정할 수 있는 행동은 최대 하나다.
                    // 다음 명시적 ID 전까지 남은 원본을 순번대로 한 번씩만 사용한다.
                    if (j.legacyScope()) legacySlots++;
                    if (j.confirmed() == null) continue;
                    check(!"UNDO".equals(j.type()));
                    while (index < actions.size() && !actions.get(index).id().equals(j.confirmed())) {
                        check(legacySlots > 0);
                        legacySlots--;
                        index++;
                    }
                    check(index < actions.size());
                    index++;
                    legacySlots = 0;
                }
                default -> throw new IllegalStateException("Unknown preference change");
            }
        }
        check(change == h.change() && actions.size() - index <= legacySlots);
        return changed;
    }

    private void project(Head h, Checkpoint cp, Set<LocalDate> changed, boolean save) {
        // 원본에서 채널별 유효일을 다시 선정해야 찜 해제로 밀려났던 8번째 날짜도 돌아온다.
        var groups = new EnumMap<Channel, Map<LocalDate,List<Signal>>>(Channel.class);
        for (var channel : Channel.values()) groups.put(channel, new TreeMap<>());
        String dictionary = replicas.current().map(CatalogReplicaRepository.Applied::dictionary).orElse(null);
        var signals = context.signals(h.user(), h.epoch(), dictionary);
        for (var s : signals.items()) {
            var channel = switch (s.type()) {
                case "PRICE_DISLIKE" -> Channel.PRICE;
                case "GENERAL_MODAL" -> Channel.MODAL;
                default -> Channel.GENERAL;
            };
            groups.get(channel).computeIfAbsent(s.date(), d -> new ArrayList<>()).add(s);
        }
        ObjectNode state = json.createObjectNode();
        if (dictionary != null) state.put("dictionaryVersion",dictionary);
        // 일별 집계는 당시 사전으로 거른 결과다. 사전이 다르거나 기록되지 않았으면 순번 기준으로만 쓴다.
        boolean reusable = cp != null && dictionary != null
                && dictionary.equals(cp.state().path("dictionaryVersion").asString(null));
        for (var channel : Channel.values()) {
            String key = channel.key + "Days";
            var previous = new HashMap<LocalDate,JsonNode>();
            if (cp != null) {
                var days = cp.state().path(key);
                check(days.isArray() && days.size() <= 7);
                for (var day : days) {
                    var date = LocalDate.parse(day.path("date").asString());
                    check(previous.put(date,day.required("bucket")) == null);
                }
            }
            var days = state.putArray(key);
            groups.get(channel).forEach((date, observed) -> {
                var bucket = reusable ? previous.get(date) : null;
                if (bucket == null || changed.contains(date)) {
                    var activity = new ContextActivity(observed, new HashSet<>(), json);
                    bucket = json.valueToTree(switch (channel) {
                        case GENERAL -> activity.general().dailyBuckets().get(0);
                        case PRICE -> activity.price();
                        case MODAL -> activity.modal();
                    });
                }
                days.addObject().put("date",date.toString()).set("bucket",bucket);
            });
            store.replace(h, channel, days);
        }
        if (save) {
            store.save(h, state);
            if (!signals.excluded().isEmpty()) {
                log.info("사전 불일치 신호 제외 source=CHECKPOINT dictionary={} excluded={}", dictionary, signals.excluded());
            }
        }
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalStateException("Inconsistent preference replay");
    }
}

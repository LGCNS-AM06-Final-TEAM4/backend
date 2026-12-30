package com.yorijori.preference.service;

import com.yorijori.preference.config.ContextPantryProperties;
import com.yorijori.preference.dto.CombinationContext;
import com.yorijori.preference.dto.CombinationContext.*;
import com.yorijori.preference.repository.CombinationContextRepository;
import com.yorijori.preference.repository.CombinationContextRepository.State;
import com.yorijori.preference.repository.ProfileRepository;
import com.yorijori.preference.repository.ProfileRepository.Profile;
import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@Slf4j
@RequiredArgsConstructor
@EnableConfigurationProperties(ContextPantryProperties.class)
public class CombinationContextService {
    private final CombinationContextRepository repository;
    private final ProfileRepository profiles;
    private final ProfileService profileService;
    private final ContextPantryProperties pantry;
    private final CatalogIndex catalogIndex;
    private final JsonMapper json;

    @Value("${preference.home.approved-dictionary:}")
    private String approvedDictionary;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<Versioned> read(String user) {
        var profile = profiles.find(user);
        if (profile.isEmpty()) return Optional.empty();
        var p = profile.get();
        var s = repository.state(user);
        require(catalogIndex.allows(s.catalog()), Failure.DICTIONARY);
        require(s.completed() != null && OnboardingCatalog.VERSION.equals(s.questionnaire()), Failure.ONBOARDING);
        require(!approvedDictionary.isBlank() && approvedDictionary.equals(s.dictionary()), Failure.DICTIONARY);
        // event_ord는 현재 epoch 내에서 유일하다. 중간 유실이나 불일치가 있으면 최신 판을 붙이지 않는다.
        require(!s.invalid() && s.resetFence() >= 0 && s.through() >= s.resetFence()
                && s.count() == s.through() - s.resetFence()
                && (s.count() == 0 || (s.firstOrd() == s.resetFence() + 1 && s.lastOrd() == s.through()))
                && s.actualLikes() == s.likes()
                && (s.likes() < 10 || s.unlocked()), Failure.EVENT_STATE);

        var dictionaries = new TreeSet<String>();
        dictionaries.add(s.dictionary());
        var safety = safety(user, p, dictionaries);
        var wishes = repository.wishes(user).stream().map(w -> {
            require(w.revision() > 0 && w.revision() <= s.authority() && w.epoch() != null
                    && w.epoch() >= 0 && w.epoch() <= p.epoch());
            return new Wish(id(w.product()), number(w.revision()));
        }).toList();
        var items = seasonings(user, dictionaries);
        var signals = repository.signals(user, p.epoch(), s.dictionary());
        if (!signals.excluded().isEmpty()) {
            log.debug("사전 불일치 신호 제외 source=PREF-I01 dictionary={} excluded={}", s.dictionary(), signals.excluded());
        }
        var activity = new ContextActivity(signals.items(), dictionaries, json);
        var versions = new Versions(number(p.epoch()), number(s.authority()), number(s.through()),
                number(p.constraintVersion()), number(s.pantry()), id(s.catalog()), s.dictionary(),
                dictionaries, "poc-scoring-v1");
        var body = new CombinationContext("1.0", user, Instant.now(), versions,
                new Personalization(number(s.likes()), s.unlocked(), "10"), onboarding(p, s),
                activity.general(), activity.price(), activity.modal(), safety, new Items<>(wishes), new Items<>(items));
        return Optional.of(new Versioned(number(p.version()), body));
    }

    private Onboarding onboarding(Profile p, State s) {
        var contexts = ids(json, s.contexts());
        Integer size = s.size();
        if (size == null && p.band() != null) {
            size = switch (p.band()) {
                case "ONE" -> 1;
                case "TWO" -> 2;
                case "THREE_FOUR" -> 3;
                case "FIVE_PLUS" -> 5;
                default -> throw new IllegalStateException();
            };
        }
        require(size == null || size > 0);
        require(p.shopping() == null || !p.shopping().isBlank());
        require(p.frequency() == null || !p.frequency().isBlank());
        // 선호 음식과 안전 제약은 식습관·비선호 응답이 아니다.
        return new Onboarding(s.questionnaire(), s.completed(), new Answers(p.shopping(),
                contexts.size() == 1 ? contexts.get(0) : null, null, null, size, p.frequency()));
    }

    private Safety safety(String user, Profile p, Set<String> dictionaries) {
        var rows = profiles.constraints(user, p.epoch());
        for (var row : rows) id(row.value().id());
        var checked = profileService.safety(p, rows);
        require(checked.allergyReady(), Failure.SAFETY);
        // 등록판의 ID를 다른 재료판에서 같은 의미로 해석하지 않는다. 승인된 대응으로 확인한 ID만 제공한다.
        require(checked.ingredientReady(), Failure.INGREDIENT_DICTIONARY_MISMATCH);
        var effective = new HashMap<String, String>();
        for (var row : rows) if (row.ingredient()) effective.put(row.key(), row.effective());
        var allergens = checked.codes().stream().map(code -> new Allergen(code, OnboardingCatalog.ALLERGEN_VERSION)).toList();
        if (!allergens.isEmpty()) dictionaries.add(OnboardingCatalog.ALLERGEN_VERSION);
        var confirmed = new LinkedHashSet<Exclusion>();
        var pending = new LinkedHashSet<Exclusion>();
        for (var row : repository.exclusions(user, p.epoch())) {
            boolean direct = "DIRECT".equals(row.source());
            boolean ingredient = "INGREDIENT".equals(row.kind());
            require(ingredient || "PRODUCT".equals(row.kind()));
            require(direct || ("SWIPE".equals(row.source()) && row.status() != null
                    && Set.of("CONFIRMED", "PENDING", "STAGED_SAFETY").contains(row.status())));
            require(!direct || ingredient);
            String target = id(ingredient ? effective.get(row.key()) : row.target());
            var item = new Exclusion(row.kind(), target, ingredient ? approvedDictionary : null);
            if (direct || "CONFIRMED".equals(row.status())) confirmed.add(item);
            else pending.add(item);
        }
        return new Safety("READY", allergens, sorted(confirmed), sorted(pending));
    }

    // 재매핑으로 ID가 바뀌어도 응답 순서는 종류와 ID로 정한다.
    private static List<Exclusion> sorted(Set<Exclusion> items) {
        return items.stream().sorted(Comparator.comparing(Exclusion::targetKind).thenComparing(Exclusion::targetId)).toList();
    }

    private List<Seasoning> seasonings(String user, Set<String> dictionaries) {
        var result = new TreeMap<String, Seasoning>();
        for (var item : repository.owned(user)) {
            var matches = pantry.seasonings().stream().filter(m -> item.dictionary().equals(m.dictionaryVersion())
                    && item.id().equals(m.pantryItemId())).toList();
            require(matches.size() == 1, Failure.PANTRY);
            String seasoning = id(matches.get(0).seasoningId());
            dictionaries.add(id(item.dictionary()));
            var value = new Seasoning(seasoning, item.dictionary());
            var previous = result.putIfAbsent(seasoning, value);
            require(previous == null || previous.equals(value), Failure.PANTRY);
        }
        return List.copyOf(result.values());
    }

    static List<String> ids(JsonMapper json, String raw) {
        var node = json.readTree(raw);
        require(node.isArray());
        var values = new LinkedHashSet<String>();
        for (var item : node) require(item.isString() && values.add(id(item.asString())));
        return List.copyOf(values);
    }

    static String id(String value) {
        require(value != null && !value.isBlank());
        return value;
    }

    static String number(long value) {
        require(value >= 0);
        return Long.toString(value);
    }

    public enum Failure {
        ONBOARDING, DICTIONARY, INGREDIENT_DICTIONARY_MISMATCH, EVENT_STATE, SAFETY, PANTRY, PRICE, INVALID_EVIDENCE
    }

    public static final class NotReady extends IllegalStateException {
        private final Failure reason;

        private NotReady(Failure reason) {
            this.reason = reason;
        }

        public Failure reason() { return reason; }
    }

    static void require(boolean valid, Failure reason) {
        if (!valid) throw new NotReady(reason);
    }

    static void require(boolean valid) {
        require(valid, Failure.INVALID_EVIDENCE);
    }
}

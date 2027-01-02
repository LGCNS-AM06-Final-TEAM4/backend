package com.yorijori.preference.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.domain.OnboardingConstraint;
import com.yorijori.preference.dto.OnboardingOptionsResponse.Ingredient;
import com.yorijori.preference.dto.OnboardingRequest;
import com.yorijori.preference.dto.ProfilePatch;
import com.yorijori.preference.dto.ProfileResponse;
import com.yorijori.preference.exception.OnboardingErrorCode;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import com.yorijori.preference.repository.OnboardingRepository;
import com.yorijori.preference.repository.ProfileRepository;
import com.yorijori.preference.repository.ProfileRepository.Profile;
import com.yorijori.preference.repository.ProfileRepository.Row;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
public class ProfileService {
    private final RecommendationQueue recommendations;
    private final ProfileRepository profiles;
    private final OnboardingRepository users;
    private final OnboardingService onboarding;
    private final OnboardingCatalog catalog;
    private final OnboardingValidator validator;

    private final CatalogReplicaRepository replicas;
    private final IngredientMappings mappings;
    private final IngredientSettlement settlement;

    ProfileService(ProfileRepository profiles, OnboardingRepository users, OnboardingService onboarding,
                   OnboardingCatalog catalog, OnboardingValidator validator, RecommendationQueue recommendations,
                   CatalogReplicaRepository replicas, IngredientMappings mappings, IngredientSettlement settlement) {
        this.replicas = replicas;
        this.mappings = mappings;
        this.settlement = settlement;
        this.recommendations = recommendations;
        this.profiles = profiles;
        this.users = users;
        this.onboarding = onboarding;
        this.catalog = catalog;
        this.validator = validator;
    }

    private Profile find(String user) {
        return profiles.find(user).orElseThrow(() -> new BusinessException(OnboardingErrorCode.USER_NOT_FOUND));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProfileResponse.Versioned get(String user) {
        var profile = find(user);
        if (profile.selection() == null) throw new BusinessException(OnboardingErrorCode.USER_NOT_FOUND);
        return response(profile, profiles.constraints(user, profile.epoch()));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProfileResponse.Search search(String user) {
        // 취향 행은 온보딩 때 생긴다. 행이 없으면 미응답이며, 탈퇴로 차단한 계정만 없는 사용자로 답한다.
        var profile = profiles.find(user).orElseThrow(() -> new BusinessException(users.withdrawn(user)
                ? OnboardingErrorCode.USER_NOT_FOUND : OnboardingErrorCode.SAFETY_CONTEXT_NOT_READY));
        var safety = safety(profile, profiles.constraints(user, profile.epoch()));
        // 상품 검색은 알레르기만 쓴다. 재료 재매핑 상태로 막지 않는다.
        if (!safety.allergyReady()) throw new BusinessException(OnboardingErrorCode.SAFETY_CONTEXT_NOT_READY);
        return new ProfileResponse.Search(List.copyOf(safety.codes()), List.of(), OnboardingCatalog.ALLERGEN_VERSION,
                Long.toString(profile.constraintVersion()));
    }

    public ProfileResponse.Versioned patch(String user, UUID key, long version, ProfilePatch patch) {
        String hash = OnboardingService.requestHash(List.of("PREF-005", version, patch));
        return onboarding.write(() -> {
            users.lockUser(user);
            var profile = find(user);
            if (profile.selection() == null) throw new BusinessException(OnboardingErrorCode.USER_NOT_FOUND);
            var receipt = users.receipt(user, key);
            if (receipt.isPresent()) {
                if (!receipt.get().equals(hash)) throw new BusinessException(CommonErrorCode.COMMAND_PAYLOAD_MISMATCH);
                return get(user);
            }
            if (profile.version() != version) throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
            replicas.holdCurrent();
            var rows = profiles.constraints(user, profile.epoch());
            var before = safety(profile, rows);
            var next = apply(user, profile, rows, patch);
            settlement.settle(user, profile.epoch());
            var current = profiles.constraints(user, profile.epoch());
            var after = safety(next, current);
            boolean changed = !before.equals(after);
            profiles.save(user, key, hash, next, changed);
            recommendations.changed(user,changed);
            if (changed) {
                profiles.invalidateSlots(user, after.ready(), after.codes(), after.ingredients(), after.products());
                profiles.publishSafety(user, after.codes(), after.retainedIngredients());
            }
            return response(find(user), current);
        });
    }

    private Profile apply(String user, Profile old, List<Row> rows, ProfilePatch patch) {
        String band = Objects.requireNonNullElse(patch.householdSize(), old.band());
        String frequency = Objects.requireNonNullElse(patch.cookingFrequency(), old.frequency());
        var options = catalog.options();
        if (!options.householdSizes().contains(band)
                || options.cookingFrequencies().stream().noneMatch(c -> c.code().equals(frequency))) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        var allergy = patch.allergy();
        String selection = allergy == null ? old.selection() : Boolean.TRUE.equals(allergy.none()) ? "NONE" : "SELECTED";
        var next = new Profile(old.version(), old.epoch(), old.constraintVersion(), band, frequency, selection,
                old.shopping(), old.foods());
        var additions = new ArrayList<>(validator.constraints(
                allergy == null ? new OnboardingRequest.Allergy(true, List.of(), List.of()) : allergy,
                patch.cannotEatSemanticIds() == null ? List.of() : patch.cannotEatSemanticIds()));
        boolean modified = !next.equals(old);
        if (patch.cannotEatSemanticIds() != null) modified |= retainIngredients(user, rows, additions);
        for (var row : rows) {
            if (!row.source().equals("DIRECT")) continue;
            var c = row.value();
            if (!c.type().equals("ALLERGEN") || allergy == null) continue;
            // 유지한 직접 입력은 검수된 매핑과 항목 ID를 보존한다.
            if (additions.remove(c)) continue;
            if (c.raw() != null) {
                var same = additions.stream().filter(a -> a.raw() != null && c.name().equals(a.name())).findFirst();
                if (same.isPresent()) {
                    additions.remove(same.get());
                    if (!c.raw().equals(same.get().raw())) {
                        profiles.updateRaw(user, row.key(), same.get().raw());
                        modified = true;
                    }
                    continue;
                }
            }
            profiles.removeDirect(user, row.key());
            modified = true;
        }
        if (!modified && additions.isEmpty()) throw new BusinessException(OnboardingErrorCode.NO_CHANGES);
        users.addDirect(user, additions);
        return next;
    }

    /**
     * 보내온 ID가 지금 화면에 보이는 ID와 같으면 바꾸지 않은 것으로 보고 원본을 그대로 둔다.
     * 다시 고른 것과 그대로 보낸 것을 구분할 수 없어 미해결 원본도 확인된 것으로 처리하지 않는다.
     * 미해결 원본과 ID는 같고 이름이 다르면 새로 고른 재료로 추가하고 원본도 남겨 둔다.
     * 화면에 없는 ID만 선택지의 재료판에서 적용판으로 옮겨 대조한다.
     */
    private boolean retainIngredients(String user, List<Row> rows, List<OnboardingConstraint> additions) {
        boolean modified = false;
        String release = rows.isEmpty() ? null : rows.get(0).release();
        var direct = rows.stream().filter(row -> row.source().equals("DIRECT") && row.ingredient()).toList();
        requireClear(direct, additions, release);
        var kept = new ArrayList<>(additions.stream().filter(a -> direct.stream().anyMatch(row -> shown(row, a))).toList());
        // 화면의 ID와 맞은 항목을 선택지의 ID로 다시 읽으면 다른 재료가 된다.
        var others = additions.stream().filter(a -> a.type().equals("INGREDIENT") && !kept.contains(a)).toList();
        for (var row : direct) {
            if (kept.stream().anyMatch(a -> shown(row, a))) continue;
            var c = row.value();
            String effective = row.effective();
            var same = others.stream().filter(a -> a.id().equals(c.id()) && Objects.equals(a.dictionary(), c.dictionary())
                    || effective != null && effective.equals(effective(a, release))).findFirst();
            if (same.isPresent()) {
                kept.add(same.get());
                continue;
            }
            if (effective == null && additions.stream().anyMatch(a -> a.type().equals("INGREDIENT")
                    && a.id().equals(c.id()) && !a.name().equals(c.name()))) continue;
            profiles.removeDirect(user, row.key());
            modified = true;
        }
        additions.removeAll(kept);
        return modified;
    }

    /**
     * 보이던 목록과 똑같이 보냈으면 바꾸지 않은 것이다. 목록이 달라졌는데 선택지와 화면의 재료판이 달라
     * 같은 ID가 두 재료를 뜻하면, 한쪽으로 짐작해 다른 재료의 제외를 빠뜨리지 않고 저장을 거절한다.
     */
    private void requireClear(List<Row> direct, List<OnboardingConstraint> additions, String release) {
        var chosen = additions.stream().filter(a -> a.type().equals("INGREDIENT")).toList();
        var sent = new TreeSet<>(chosen.stream().map(OnboardingConstraint::id).toList());
        var shown = new TreeSet<>(direct.stream()
                .map(row -> row.effective() == null ? row.value().id() : row.effective()).toList());
        if (sent.equals(shown)) return;
        // 재료판이 철회된 동안에는 옮긴 재료가 원본 ID로 보인다. 그 전에 연 화면의 ID와 대조할 수 없다.
        boolean hidden = release == null && direct.stream().anyMatch(row -> row.applied() != null
                && !row.applied().target().semanticId().equals(row.value().id()));
        boolean ambiguous = chosen.stream().anyMatch(a -> direct.stream().anyMatch(row -> a.id().equals(row.effective()))
                && !a.id().equals(effective(a, release)));
        if (hidden || ambiguous) throw new BusinessException(OnboardingErrorCode.SAFETY_CONTEXT_NOT_READY);
    }

    private static boolean shown(Row row, OnboardingConstraint addition) {
        if (!addition.type().equals("INGREDIENT")) return false;
        String effective = row.effective();
        return effective != null ? effective.equals(addition.id())
                : addition.id().equals(row.value().id()) && addition.name().equals(row.value().name());
    }

    /** 재확인할 제약. 원본 ID와 이름, 자동으로 바꾸지 못한 이유를 담는다. */
    public record Unresolved(String constraintId, String source, String semanticId, String name, String reason) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Unresolved> unresolved(String user) {
        var rows = profiles.constraints(user, find(user).epoch()).stream().filter(Row::ingredient).toList();
        var verdicts = mappings.judge(rows, rows.isEmpty() ? null : rows.get(0).release());
        return rows.stream().filter(row -> row.effective() == null).map(row -> new Unresolved(row.key(), row.source(),
                row.value().id(), row.value().name(), verdicts.get(row.key()).reason())).toList();
    }

    /**
     * 미해결 제약을 사용자가 다시 고른 재료에 연결한다. 공개 API는 승인 전이라 내부에서만 호출한다.
     *
     * @return 이미 해결됐거나 없는 제약이면 아무것도 바꾸지 않고 false
     */
    public boolean reconfirm(String user, String constraintId, String semanticId) {
        return onboarding.write(() -> {
            users.lockUser(user);
            var profile = find(user);
            replicas.holdCurrent();
            var rows = profiles.constraints(user, profile.epoch());
            var target = rows.stream().filter(row -> row.key().equals(constraintId) && row.ingredient()
                    && row.linked() && row.effective() == null).findFirst();
            if (target.isEmpty()) return false;
            var chosen = catalog.ingredient(semanticId);
            var value = new OnboardingConstraint("INGREDIENT", chosen.semanticId(), chosen.name(), null, null,
                    catalog.ingredientRelease());
            // 지금 적용한 재료판에서 확인되지 않는 선택지는 또 다른 미해결 제약이 된다.
            if (effective(value, target.get().release()) == null) {
                throw new BusinessException(OnboardingErrorCode.SAFETY_CONTEXT_NOT_READY);
            }
            profiles.reconfirm(user, constraintId, value);
            settlement.settle(user, profile.epoch());
            var after = safety(profile, profiles.constraints(user, profile.epoch()));
            profiles.advanceSafety(user);
            profiles.advanceProfile(user);
            recommendations.changed(user, true);
            profiles.invalidateSlots(user, after.ready(), after.codes(), after.ingredients(), after.products());
            profiles.publishSafety(user, after.codes(), after.retainedIngredients());
            return true;
        });
    }

    /** 아직 저장하지 않은 직접 등록이 적용 재료판에서 갖는 유효 ID. */
    private String effective(OnboardingConstraint addition, String release) {
        return mappings.judge(List.of(new Row("new", "DIRECT", addition, null, null, null, release)), release)
                .get("new").semanticId();
    }

    /** ingredients는 적용 재료판의 유효 ID다. unresolved에는 자동으로 바꾸지 못한 원본 ID가 남는다. */
    record Safety(boolean allergyReady, Set<String> codes, Set<String> ingredients, Set<String> products,
                  Set<String> unresolved) {
        Safety(boolean allergyReady, Set<String> codes, Set<String> ingredients, Set<String> products) {
            this(allergyReady, codes, ingredients, products, Set.of());
        }

        boolean ingredientReady() { return unresolved.isEmpty(); }

        boolean ready() { return allergyReady && ingredientReady(); }

        // 이벤트에는 준비 여부 필드가 없다. 미해결 원본을 빼면 소비자가 제약이 풀린 것으로 볼 수 있다.
        Set<String> retainedIngredients() {
            var all = new TreeSet<>(ingredients);
            all.addAll(unresolved);
            return all;
        }

        /** 회원에게 제약이 있는 항목만 상품 정보가 확인됐는지 본다. 알레르기가 없는 회원에게는 미확인 상품도 보여 준다. */
        boolean verified(JsonNode item) {
            return (codes.isEmpty() || "COMPLETE".equals(item.path("safetyInfoStatus").asString("")))
                    && (ingredients.isEmpty() || "COMPLETE".equals(item.path("ingredientInfoStatus").asString("")));
        }
    }

    Safety safety(Profile profile, List<Row> rows) {
        var codes = new TreeSet<String>();
        var effectiveIds = new TreeSet<String>();
        var products = new TreeSet<String>();
        var unresolved = new TreeSet<String>();
        boolean verified = true;
        boolean hasAllergy = false;
        for (var row : rows) {
            var c = row.value();
            switch (c.type()) {
                case "ALLERGEN" -> {
                    hasAllergy = true;
                    if ("MAPPED".equals(c.mapping()) && OnboardingCatalog.ALLERGEN_VERSION.equals(c.dictionary())
                            && catalog.search("").items().stream().anyMatch(a -> a.allergenCode().equals(c.id()))) {
                        codes.add(c.id());
                    } else {
                        verified = false;
                    }
                }
                case "INGREDIENT" -> {
                    String effective = row.effective();
                    if (effective != null) effectiveIds.add(effective);
                    else unresolved.add(c.id());
                }
                case "PRODUCT" -> products.add(c.id());
            }
        }
        boolean answered = hasAllergy ? "SELECTED".equals(profile.selection()) : "NONE".equals(profile.selection());
        return new Safety(verified && answered, codes, effectiveIds, products, unresolved);
    }

    private ProfileResponse.Versioned response(Profile p, List<Row> rows) {
        var allergens = new ArrayList<ProfileResponse.Allergen>();
        var custom = new ArrayList<ProfileResponse.Custom>();
        var direct = new ArrayList<Ingredient>();
        var entries = new LinkedHashMap<String, ProfileResponse.Entry>();
        for (var row : rows) {
            var c = row.value();
            if (c.type().equals("INGREDIENT")) {
                String effective = row.effective();
                String shown = effective == null ? c.id() : effective;
                // 합쳐진 재료는 한 번만 보여 주고, 미해결 제약은 등록 당시 ID와 이름을 유지한다.
                String name = shown.equals(c.id()) ? c.name() : catalog.options().cannotEatIngredients().stream()
                        .filter(i -> i.semanticId().equals(shown)).map(Ingredient::name).findFirst().orElse(c.name());
                if (row.source().equals("DIRECT") && direct.stream().noneMatch(i -> i.semanticId().equals(shown))) {
                    direct.add(new Ingredient(shown, name));
                }
                entries.computeIfAbsent(shown, id -> new ProfileResponse.Entry(id, name, new LinkedHashSet<>()))
                        .sources().add(row.source());
            } else if (c.type().equals("ALLERGEN")) {
                if (c.raw() == null) allergens.add(new ProfileResponse.Allergen(c.id(), c.name()));
                else custom.add(new ProfileResponse.Custom(row.key(), c.raw(), c.mapping(),
                        "MAPPED".equals(c.mapping()) ? c.id() : null));
            }
        }
        var foods = catalog.options().foodCards().stream().filter(f -> p.foods().contains(f.foodId())).toList();
        var allergy = new ProfileResponse.Allergy("NONE".equals(p.selection()), allergens,
                custom.stream().map(ProfileResponse.Custom::rawInput).toList());
        return new ProfileResponse.Versioned(p.version(), p.epoch(), new ProfileResponse(p.band(), p.frequency(),
                allergy, direct, new ProfileResponse.ReadOnly(p.shopping(), foods), custom, List.copyOf(entries.values())));
    }
}

package com.yorijori.preference.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.domain.OnboardingConstraint;
import com.yorijori.preference.dto.OnboardingOptionsResponse.Ingredient;
import com.yorijori.preference.dto.OnboardingRequest;
import com.yorijori.preference.dto.ProfilePatch;
import com.yorijori.preference.dto.ProfileResponse;
import com.yorijori.preference.exception.OnboardingErrorCode;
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

    ProfileService(ProfileRepository profiles, OnboardingRepository users, OnboardingService onboarding,
                   OnboardingCatalog catalog, OnboardingValidator validator, RecommendationQueue recommendations) {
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
        var profile = find(user);
        var safety = safety(profile, profiles.constraints(user, profile.epoch()));
        if (!safety.ready()) throw new BusinessException(OnboardingErrorCode.SAFETY_CONTEXT_NOT_READY);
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
            var rows = profiles.constraints(user, profile.epoch());
            var before = safety(profile, rows);
            var next = apply(user, profile, rows, patch);
            var current = profiles.constraints(user, profile.epoch());
            var after = safety(next, current);
            boolean changed = !before.equals(after);
            profiles.save(user, key, hash, next, changed);
            recommendations.changed(user,changed);
            if (changed) {
                profiles.invalidate(user, after.ready(), after.codes(), after.ingredients(), after.products());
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
        for (var row : rows) {
            if (!row.source().equals("DIRECT")) continue;
            var c = row.value();
            if (!(c.type().equals("ALLERGEN") && allergy != null
                    || c.type().equals("INGREDIENT") && patch.cannotEatSemanticIds() != null)) continue;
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

    record Safety(boolean ready, Set<String> codes, Set<String> ingredients, Set<String> products) {
        /** 회원에게 제약이 있는 항목만 상품 정보가 확인됐는지 본다. 알레르기가 없는 회원에게는 미확인 상품도 보여 준다. */
        boolean verified(JsonNode item) {
            return (codes.isEmpty() || "COMPLETE".equals(item.path("safetyInfoStatus").asString("")))
                    && (ingredients.isEmpty() || "COMPLETE".equals(item.path("ingredientInfoStatus").asString("")));
        }
    }

    Safety safety(Profile profile, List<Row> rows) {
        var codes = new TreeSet<String>();
        var ingredients = new TreeSet<String>();
        var products = new TreeSet<String>();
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
                case "INGREDIENT" -> ingredients.add(c.id());
                case "PRODUCT" -> products.add(c.id());
            }
        }
        boolean answered = hasAllergy ? "SELECTED".equals(profile.selection()) : "NONE".equals(profile.selection());
        return new Safety(verified && answered, codes, ingredients, products);
    }

    private ProfileResponse.Versioned response(Profile p, List<Row> rows) {
        var allergens = new ArrayList<ProfileResponse.Allergen>();
        var custom = new ArrayList<ProfileResponse.Custom>();
        var direct = new ArrayList<Ingredient>();
        var entries = new LinkedHashMap<String, ProfileResponse.Entry>();
        for (var row : rows) {
            var c = row.value();
            if (c.type().equals("INGREDIENT")) {
                if (row.source().equals("DIRECT")) direct.add(new Ingredient(c.id(), c.name()));
                entries.computeIfAbsent(c.id(), id -> new ProfileResponse.Entry(id, c.name(), new LinkedHashSet<>()))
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

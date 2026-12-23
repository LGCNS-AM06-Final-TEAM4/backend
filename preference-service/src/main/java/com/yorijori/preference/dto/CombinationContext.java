package com.yorijori.preference.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/** API-PREF-I01 v1은 공통 응답 래퍼 없이 전송한다. */
public record CombinationContext(String schemaVersion, String userId, Instant generatedAt, Versions versions,
        Personalization personalization, Onboarding onboarding, General generalPreference, Price pricePreference,
        Modal generalModalPreference, Safety safety, Items<Wish> wishlist, Items<Seasoning> pantry) {
    public record Versioned(String profileVersion, CombinationContext body) {}
    public record ErrorBody(String schemaVersion, String code, String message, boolean retryable, String traceId) {}
    public record Versions(String preferenceEpoch, String authorityRevision, String throughEventOrd,
            String constraintVersion, String pantryRevision, String catalogVersion, String dictionaryVersion,
            Set<String> referencedDictionaryVersions, String scoringPolicyVersion) {}
    public record Personalization(String confirmedLikeCount, boolean personalizationUnlocked, String unlockThreshold) {}
    public record Onboarding(String questionnaireVersion, Instant completedAt, Answers answers) {}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Answers(String shoppingType, String usageContext, List<String> dietHabits,
            List<String> dislikedIngredientIds, Integer householdSize, String cookingFrequency) {}
    public record General(String status, int aggregationVersion, String numericPolicy, String mDenominator,
            String smoothingK, List<LocalDate> activityDates, List<Bucket> dailyBuckets, List<Weight> attributeWeights) {}
    public record Bucket(LocalDate activityDate, String likeCount, String tasteDislikeCount, List<Stat> attributeStats) {}
    public record Stat(String attributeId, String positive, String negative) {}
    public record Weight(String attributeId, String weight) {}
    public record Price(String status, String policy, List<LocalDate> activityDates, List<Group> groups) {}
    public record Group(String departmentId, String productTypeId, List<Observation> observations) {}
    public record Observation(LocalDate activityDate, String productId, String priceKrw) {}
    public record Modal(String status, String policy, String lambda, List<LocalDate> activityDates, List<Event> events) {}
    public record Event(String eventId, LocalDate activityDate, String productId, List<String> frozenAttributeIds,
            String catalogVersion, String dictionaryVersion) {}
    public record Safety(String status, List<Allergen> allergens, List<Exclusion> confirmedExclusions,
            List<Exclusion> pendingExclusions) {}
    public record Allergen(String allergenId, String dictionaryVersion) {}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Exclusion(String targetKind, String targetId, String dictionaryVersion) {}
    public record Items<T>(List<T> items) {}
    public record Wish(String productId, String stateVersion) {}
    public record Seasoning(String seasoningId, String dictionaryVersion) {}
}

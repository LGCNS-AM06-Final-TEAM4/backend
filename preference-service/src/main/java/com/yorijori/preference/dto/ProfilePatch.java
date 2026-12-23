package com.yorijori.preference.dto;

import java.util.List;

public record ProfilePatch(String householdSize, String cookingFrequency,
                           OnboardingRequest.Allergy allergy, List<String> cannotEatSemanticIds) {}

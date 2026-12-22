package com.yorijori.preference.domain;

public record OnboardingConstraint(
        String type,
        String id,
        String name,
        String raw,
        String mapping,
        String dictionary
) {}

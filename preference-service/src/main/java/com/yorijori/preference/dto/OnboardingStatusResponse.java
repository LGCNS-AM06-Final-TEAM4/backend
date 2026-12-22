package com.yorijori.preference.dto;

import java.time.Instant;

public record OnboardingStatusResponse(boolean onboardingCompleted, Instant completedAt) {}

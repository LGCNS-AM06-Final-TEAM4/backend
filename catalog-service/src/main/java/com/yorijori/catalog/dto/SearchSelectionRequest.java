package com.yorijori.catalog.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public record SearchSelectionRequest(@NotNull UUID queryId, @NotBlank String productId, @NotNull Source source,
        @NotBlank String selectionToken) {
    public enum Source { RESULTS, AUTOCOMPLETE }
}
